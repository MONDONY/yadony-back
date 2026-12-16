package com.yadony.api.matching;

import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.CommissionRateResolver;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.BidCustomItemRequest;
import com.yadony.api.matching.dto.BidGridItemRequest;
import com.yadony.api.matching.dto.BidNegotiationCounterRequest;
import com.yadony.api.matching.dto.BidNegotiationResponse;
import com.yadony.api.matching.dto.BidNegotiationStartRequest;
import com.yadony.api.matching.dto.BidNegotiationSummaryResponse;
import com.yadony.api.matching.events.BidNegotiationMessagePostedEvent;
import com.yadony.api.matching.events.CashBidCreatedEvent;
import com.yadony.api.payments.cash.PaymentMethod;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("BidNegotiationService — moteur de rounds")
class BidNegotiationServiceTest {

    @Mock private BidRepository bidRepository;
    @Mock private AnnouncementRepository announcementRepository;
    @Mock private UserRepository userRepository;
    @Mock private BidNegotiationMessageRepository messageRepository;
    @Mock private BidCustomItemRepository customItemRepository;
    @Mock private BidGridItemRepository bidGridItemRepository;
    @Mock private AnnouncementPriceGridItemRepository annGridItemRepository;
    @Mock private BidPhotoService bidPhotoService;
    @Mock private CommissionRateResolver commissionRateResolver;
    @Mock private AuditService auditService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private BidService bidService;
    @Mock private BidNegotiationMobileMoneyPort mobileMoneyPort;
    @Mock private com.yadony.api.common.commission.CommissionGridService commissionGridService;
    @Mock private HttpServletRequest httpRequest;

    /** Surcharges du profil test : 3 tours, 1 h d'inactivité, 24 h pour payer. */
    private final MatchingNegotiationConfig config = new MatchingNegotiationConfig(3, 1, 24, "-");

    private BidNegotiationService service;

    private static final String SENDER_UID = "uid-sender-nego";
    private static final String TRAVELER_UID = "uid-traveler-nego";
    private static final String THIRD_UID = "uid-third-nego";
    private static final UUID SENDER_ID = UUID.randomUUID();
    private static final UUID TRAVELER_ID = UUID.randomUUID();
    private static final UUID THIRD_ID = UUID.randomUUID();
    private static final UUID ANNOUNCEMENT_ID = UUID.randomUUID();
    private static final UUID BID_ID = UUID.randomUUID();

    private final com.yadony.api.common.RecipientAccountResolver recipientResolver =
            org.mockito.Mockito.mock(com.yadony.api.common.RecipientAccountResolver.class);

    /** Taux de change de la vraie règle douane : l'euro se convertit sans lecture. */
    private final com.yadony.api.payments.currency.ExchangeRateLookup exchangeRateLookup =
            org.mockito.Mockito.mock(com.yadony.api.payments.currency.ExchangeRateLookup.class);

    @BeforeEach
    void setUp() {
        service = new BidNegotiationService(
                bidRepository, announcementRepository, userRepository, messageRepository,
                customItemRepository, bidGridItemRepository, annGridItemRepository,
                bidPhotoService, commissionRateResolver, auditService, eventPublisher,
                config, bidService, mobileMoneyPort, commissionGridService,
                new BidRecipientDesignation(recipientResolver, auditService),
                new com.yadony.api.common.customs.CustomsValuePolicy(
                        new com.yadony.api.payments.currency.ExchangeRateService(exchangeRateLookup)));
    }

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

    private static void setUpdatedAt(Object entity, LocalDateTime value) {
        try {
            Field f = com.yadony.api.common.BaseEntity.class.getDeclaredField("updatedAt");
            f.setAccessible(true);
            f.set(entity, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private UserEntity buildSender() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(SENDER_UID);
        u.setUsername("user-sender");
        u.setFirstName("Aminata");
        u.getRoles().add(Role.SENDER);
        setId(u, SENDER_ID);
        return u;
    }

    private UserEntity buildTraveler() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(TRAVELER_UID);
        u.setUsername("user-traveler");
        u.setFirstName("Moussa");
        u.getRoles().add(Role.TRAVELER);
        setId(u, TRAVELER_ID);
        return u;
    }

    private UserEntity buildThirdParty() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(THIRD_UID);
        u.setUsername("user-third");
        setId(u, THIRD_ID);
        return u;
    }

    private AnnouncementEntity buildAnnouncement() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(TRAVELER_ID);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now(ZoneOffset.UTC).plusDays(10));
        a.setAvailableKg(BigDecimal.valueOf(20));
        a.setTotalKg(BigDecimal.valueOf(20));
        a.setPricePerKg(BigDecimal.valueOf(5));
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setCurrency("EUR");
        a.setNegotiable(true);
        setId(a, ANNOUNCEMENT_ID);
        return a;
    }

    private BidEntity buildNegotiatingBid() {
        BidEntity b = new BidEntity();
        b.setAnnouncementId(ANNOUNCEMENT_ID);
        b.setSenderId(SENDER_ID);
        b.setStatus(BidStatus.NEGOTIATING);
        b.setNegotiationRound(1);
        b.setCommissionRate(new BigDecimal("0.05"));
        b.setCurrency("EUR");
        b.setWeightKg(new BigDecimal("5.0"));
        b.setDescription("Vêtements");
        b.setContentCategory("CLOTHING");
        setId(b, BID_ID);
        setUpdatedAt(b, LocalDateTime.now(ZoneOffset.UTC));
        return b;
    }

    private BidNegotiationStartRequest buildStartRequest(BigDecimal proposed) {
        return buildStartRequest(proposed, null, null);
    }

    private BidNegotiationStartRequest buildStartRequest(BigDecimal proposed,
                                                        List<BidCustomItemRequest> customItems,
                                                        List<BidGridItemRequest> gridItems) {
        return new BidNegotiationStartRequest(
                new BigDecimal("5.0"), "Vêtements", "CLOTHING",
                "Fatou Sarr", "+221701234567", true,
                "CASH", null, null, null,
                proposed, customItems, gridItems);
    }

    private BidNegotiationMessageEntity lastMessageFrom(UUID authorId, String gross) {
        BidNegotiationMessageEntity m = BidNegotiationMessageEntity.create(
                BID_ID, authorId, BidNegotiationMessageKind.PROPOSAL,
                gross == null ? null : new BigDecimal(gross), null);
        setId(m, UUID.randomUUID());
        return m;
    }

    private void stubSavedBid() {
        when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) {
                setId(b, BID_ID);
            }
            return b;
        });
    }

    // ─── propose ────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("propose")
    class Propose {

        @Test
        @DisplayName("trajet non négociable → 422 announcement-not-negotiable")
        void propose_onNonNegotiableAnnouncement_throws422() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setNegotiable(false);

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> service.propose(
                    ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("announcement-not-negotiable");
                    });

            verify(bidRepository, never()).save(any(BidEntity.class));
            verifyNoInteractions(auditService);
        }

        private BidNegotiationStartRequest startRequestSized(String weightKg, String itemSize) {
            return new BidNegotiationStartRequest(
                    new BigDecimal(weightKg), "Vêtements", "CLOTHING",
                    "Fatou Sarr", "+221701234567", true,
                    "CASH", null, null, null,
                    new BigDecimal("45.00"), null, null, itemSize);
        }

        private AnnouncementEntity stubSizedTrip(BigDecimal maxKg, ItemSize maxSize) {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setMaxParcelWeightKg(maxKg);
            announcement.setMaxItemSize(maxSize);
            // Assez de kilos restants : seul le contrôle par colis doit refuser (le poids max, pas la capacité).
            announcement.setAvailableKg(BigDecimal.valueOf(100));
            announcement.setTotalKg(BigDecimal.valueOf(100));
            lenient().when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            lenient().when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            lenient().when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            lenient().when(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.CASH);
            lenient().when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            lenient().when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            lenient().when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                if (b.getId() == null) {
                    setId(b, BID_ID);
                }
                return b;
            });
            return announcement;
        }

        @Test
        @DisplayName("négociation : 25 kg sur un trajet à 20 kg max → 422 parcel-too-heavy, aucun fil ouvert")
        void negotiationStart_appliesSameRule_parcelTooHeavy() {
            stubSizedTrip(new BigDecimal("20.00"), null);

            assertThatThrownBy(() -> service.propose(ANNOUNCEMENT_ID, SENDER_UID,
                    startRequestSized("25", null), httpRequest))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("parcel-too-heavy");
                    });
            verify(bidRepository, never()).save(any(BidEntity.class));
            verifyNoInteractions(auditService);
        }

        @Test
        @DisplayName("négociation : taille L sur un trajet de taille max M → 422 parcel-too-big")
        void negotiationStart_appliesSameRule_parcelTooBig() {
            stubSizedTrip(null, ItemSize.M);

            assertThatThrownBy(() -> service.propose(ANNOUNCEMENT_ID, SENDER_UID,
                    startRequestSized("5", "L"), httpRequest))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            ex -> assertThat(ex.getErrorCode()).isEqualTo("parcel-too-big"));
            verify(bidRepository, never()).save(any(BidEntity.class));
        }

        private BidNegotiationStartRequest withParcelValue(String parcelValue, Boolean acknowledged) {
            return new BidNegotiationStartRequest(
                    new BigDecimal("5.0"), "Vêtements", "CLOTHING",
                    "Fatou Sarr", "+221701234567", true,
                    "CASH", null, null, null,
                    new BigDecimal("45.00"), null, null, null, null, null, null, null,
                    parcelValue == null ? null : new BigDecimal(parcelValue), acknowledged);
        }

        @SuppressWarnings("unchecked")
        private java.util.Map<String, Object> proposedAuditPayload() {
            ArgumentCaptor<java.util.Map<String, Object>> payload = ArgumentCaptor.forClass(java.util.Map.class);
            verify(auditService).log(eq("BID"), any(), eq("BID_NEGOTIATION_PROPOSED"), eq(SENDER_ID), payload.capture());
            return payload.getValue();
        }

        private BidEntity savedThreadBid() {
            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            return captor.getValue();
        }

        @Test
        @DisplayName("valeur > 500 € sans case cochée → 422 customs-risk-not-acknowledged, aucun fil ouvert")
        void propose_highValueWithoutAck_throws422CustomsRiskNotAcknowledged() {
            stubSizedTrip(null, null);

            for (Boolean acknowledged : java.util.Arrays.asList(null, Boolean.FALSE)) {
                assertThatThrownBy(() -> service.propose(ANNOUNCEMENT_ID, SENDER_UID,
                        withParcelValue("650", acknowledged), httpRequest))
                        .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                            assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                            assertThat(ex.getErrorCode()).isEqualTo("customs-risk-not-acknowledged");
                        });
            }
            verify(bidRepository, never()).save(any(BidEntity.class));
            verifyNoInteractions(auditService);
        }

        @Test
        @DisplayName("valeur > 500 € cochée → montant, devise du trajet, équivalent euros et heure de signature sur le fil")
        void propose_highValueWithAck_savesParcelValueAndAckTimestamp() {
            AnnouncementEntity announcement = stubSizedTrip(null, null);
            LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC);

            service.propose(ANNOUNCEMENT_ID, SENDER_UID, withParcelValue("650", true), httpRequest);

            BidEntity bid = savedThreadBid();
            assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("650");
            assertThat(bid.getParcelValueCurrency()).isEqualTo("EUR").isEqualTo(announcement.getCurrency());
            assertThat(bid.getParcelValueEur()).isEqualByComparingTo("650.0000");
            assertThat(bid.getCustomsRiskAcknowledgedAt()).isBetween(before, LocalDateTime.now(ZoneOffset.UTC));
            // Audit : valeur (montant devise) et heure de signature tracées.
            assertThat(proposedAuditPayload())
                    .containsEntry("parcelValue", "650 EUR")
                    .containsEntry("customsRiskAcknowledgedAt", bid.getCustomsRiskAcknowledgedAt().toString());
        }

        @Test
        @DisplayName("valeur ≤ 500 € cochée → valeur et signature enregistrées (avertissement à toute valeur)")
        void propose_lowValueWithAck_savesValueAndAckTimestamp() {
            stubSizedTrip(null, null);

            service.propose(ANNOUNCEMENT_ID, SENDER_UID, withParcelValue("499.99", true), httpRequest);

            BidEntity bid = savedThreadBid();
            assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("499.99");
            assertThat(bid.getParcelValueCurrency()).isEqualTo("EUR");
            assertThat(bid.getParcelValueEur()).isEqualByComparingTo("499.9900");
            assertThat(bid.getCustomsRiskAcknowledgedAt()).isNotNull();
        }

        @Test
        @DisplayName("500 € exactement sans case cochée → fil ouvert (seuil strict), aucune signature")
        void propose_exactly500WithoutAck_accepted() {
            stubSizedTrip(null, null);

            service.propose(ANNOUNCEMENT_ID, SENDER_UID, withParcelValue("500.00", null), httpRequest);

            BidEntity bid = savedThreadBid();
            assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("500");
            assertThat(bid.getParcelValueEur()).isEqualByComparingTo("500.0000");
            assertThat(bid.getCustomsRiskAcknowledgedAt()).isNull();
        }

        @Test
        @DisplayName("ancienne app sans valeur → fil ouvert, quatre champs nuls")
        void propose_noParcelValue_legacyAccepted_fieldsNull() {
            stubSizedTrip(null, null);

            service.propose(ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest);

            BidEntity bid = savedThreadBid();
            assertThat(bid.getParcelValueAmount()).isNull();
            assertThat(bid.getParcelValueCurrency()).isNull();
            assertThat(bid.getParcelValueEur()).isNull();
            assertThat(bid.getCustomsRiskAcknowledgedAt()).isNull();
            verifyNoInteractions(exchangeRateLookup);
            // Audit : sans valeur ni signature, aucune des deux clés n'est tracée.
            assertThat(proposedAuditPayload()).doesNotContainKeys("parcelValue", "customsRiskAcknowledgedAt");
        }

        @Test
        @DisplayName("négociation sans taille sur un trajet avec taille max → fil ouvert, taille du bid nulle")
        void negotiationStart_withoutItemSize_onSizedTrip_accepted() {
            stubSizedTrip(new BigDecimal("20.00"), ItemSize.M);

            service.propose(ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getItemSize()).isNull();
        }

        @Test
        @DisplayName("négociation : la taille indiquée est enregistrée sur le bid")
        void negotiationStart_recordsItemSize() {
            stubSizedTrip(null, ItemSize.L);

            service.propose(ANNOUNCEMENT_ID, SENDER_UID, startRequestSized("5", "m"), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getItemSize()).isEqualTo(ItemSize.M);
        }

        @Test
        @DisplayName("proposition avec identifiant → compte désigné, @identifiant, numéro nul, audit")
        void propose_byUsername_designatesAccount() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            UUID accountId = UUID.randomUUID();
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            when(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.CASH);
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            when(recipientResolver.resolve(SENDER_ID, "awa.diallo"))
                    .thenReturn(new com.yadony.api.common.RecipientAccount(accountId, "awa.diallo"));
            stubSavedBid();

            service.propose(ANNOUNCEMENT_ID, SENDER_UID, new BidNegotiationStartRequest(
                    new BigDecimal("5.0"), "Vêtements", "CLOTHING", null, null, true, "CASH", null, null, null,
                    new BigDecimal("45.00"), null, null, null, null, null, null, "awa.diallo"), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getRecipientUserId()).isEqualTo(accountId);
            assertThat(captor.getValue().getRecipientName()).isEqualTo("@awa.diallo");
            assertThat(captor.getValue().getRecipientPhone()).isNull();
            verify(auditService).log(eq("BID"), eq(BID_ID), eq("RECIPIENT_DESIGNATED_BY_USERNAME"),
                    eq(SENDER_ID), anyMap());
        }

        @Test
        @DisplayName("proposition sans destinataire → 422 recipient-required, rien d'enregistré")
        void propose_withoutRecipient_422() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            lenient().when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            lenient().when(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.CASH);
            lenient().when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            lenient().when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));

            assertThatThrownBy(() -> service.propose(ANNOUNCEMENT_ID, SENDER_UID,
                    new BidNegotiationStartRequest(new BigDecimal("5.0"), "Vêtements", "CLOTHING", null, null, true,
                            "CASH", null, null, null, new BigDecimal("45.00"), null, null, null, null, null, null, null), httpRequest))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("recipient-required"));
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("proposition valide → bid NEGOTIATING, round 1, message PROPOSAL, taux snapshoté, audit")
        void propose_valid_createsNegotiatingBid() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            when(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.CASH);
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            stubSavedBid();

            BidNegotiationResponse response = service.propose(
                    ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest);

            ArgumentCaptor<BidEntity> bidCaptor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(bidCaptor.capture());
            BidEntity saved = bidCaptor.getValue();
            assertThat(saved.getStatus()).isEqualTo(BidStatus.NEGOTIATING);
            assertThat(saved.getNegotiationRound()).isEqualTo(1);
            assertThat(saved.getCommissionRate()).isEqualByComparingTo("0.05");
            assertThat(saved.getSenderId()).isEqualTo(SENDER_ID);
            assertThat(saved.getAnnouncementId()).isEqualTo(ANNOUNCEMENT_ID);
            assertThat(saved.getCurrency()).isEqualTo("EUR");
            assertThat(saved.getContentCategory()).isEqualTo("CLOTHING");
            assertThat(saved.getRecipientName()).isEqualTo("Fatou Sarr");

            ArgumentCaptor<BidNegotiationMessageEntity> msgCaptor =
                    ArgumentCaptor.forClass(BidNegotiationMessageEntity.class);
            verify(messageRepository).save(msgCaptor.capture());
            assertThat(msgCaptor.getValue().getKind()).isEqualTo(BidNegotiationMessageKind.PROPOSAL);
            assertThat(msgCaptor.getValue().getProposedGrossEur()).isEqualByComparingTo("45.00");
            assertThat(msgCaptor.getValue().getAuthorId()).isEqualTo(SENDER_ID);

            verify(auditService).log(eq("BID"), eq(BID_ID), eq("BID_NEGOTIATION_PROPOSED"),
                    eq(SENDER_ID), anyMap());
            verify(eventPublisher).publishEvent(any(BidNegotiationMessagePostedEvent.class));
            // Détection automatique d'envoi d'argent : la description part après le commit.
            verify(eventPublisher).publishEvent(new com.yadony.api.matching.events.BidDescriptionSubmittedEvent(
                    BID_ID, SENDER_ID, saved.getDescription()));

            assertThat(response.bidId()).isEqualTo(BID_ID);
            assertThat(response.status()).isEqualTo("NEGOTIATING");
            assertThat(response.round()).isEqualTo(1);
            assertThat(response.maxRounds()).isEqualTo(3);
            assertThat(response.proposedGrossEur()).isEqualByComparingTo("45.00");
            assertThat(response.counterpartyGpPro()).isFalse();
        }

        @Test
        @DisplayName("grille en vigueur → grille, taux spécial et facteur du bon figés sur le bid")
        void propose_withGrid_freezesGridAndReductions() {
            UUID gridId = UUID.randomUUID();
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            when(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.CASH);
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            com.yadony.api.common.commission.CommissionGrid grid = new com.yadony.api.common.commission.CommissionGrid(
                    gridId, LocalDateTime.MIN, List.of(), java.util.Map.of());
            when(commissionGridService.current()).thenReturn(Optional.of(grid));
            // Le fil créé relit sa grille figée pour convertir le brut proposé (notification, réponse).
            when(commissionGridService.require(gridId)).thenReturn(grid);
            when(commissionRateResolver.reductions(TRAVELER_ID, SENDER_ID, null, null, null))
                    .thenReturn(new com.yadony.api.common.commission.CommissionReductions(
                            new BigDecimal("0.030000"), null, new BigDecimal("0.500")));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            stubSavedBid();

            service.propose(ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest);

            ArgumentCaptor<BidEntity> bidCaptor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(bidCaptor.capture());
            BidEntity saved = bidCaptor.getValue();
            assertThat(saved.getCommissionGridId()).isEqualTo(gridId);
            assertThat(saved.getCommissionOverrideRate()).isEqualByComparingTo("0.03");
            assertThat(saved.getCommissionVoucherFactor()).isEqualByComparingTo("0.5");
            assertThat(saved.getCommissionRate()).isEqualByComparingTo("0.05");
        }

        @Test
        @DisplayName("aucune grille → rien de nouveau n'est figé, les réductions ne sont pas lues")
        void propose_noGrid_freezesNothingNew() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            when(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.CASH);
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            when(commissionGridService.current()).thenReturn(Optional.empty());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            stubSavedBid();

            service.propose(ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest);

            ArgumentCaptor<BidEntity> bidCaptor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(bidCaptor.capture());
            BidEntity saved = bidCaptor.getValue();
            assertThat(saved.getCommissionGridId()).isNull();
            assertThat(saved.getCommissionOverrideRate()).isNull();
            assertThat(saved.getCommissionVoucherFactor()).isNull();
            verify(commissionRateResolver, never()).reductions(any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("la contrepartie GP Pro est signalée à l'expéditeur")
        void propose_exposesTravelerGpProBadge() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            UserEntity traveler = buildTraveler();
            traveler.setGpPro(true);

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            when(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.CASH);
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            stubSavedBid();

            BidNegotiationResponse response = service.propose(
                    ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest);

            assertThat(response.counterpartyGpPro()).isTrue();
        }

        @Test
        @DisplayName("une garde partagée qui refuse (déjà une demande) remonte telle quelle en 409")
        void propose_delegatesToSharedGuards_alreadyBid() {
            // La logique réelle des gardes vit dans BidService#assertCanBidOn et est
            // couverte par BidServiceTest / BidCreateGuardTest : ici on vérifie
            // uniquement que la négociation les applique et propage leur refus.
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING"))
                    .thenThrow(new YadonyBusinessException(HttpStatus.CONFLICT, "already-bid",
                            "Demande existante", "Vous avez déjà une demande en cours"));

            assertThatThrownBy(() -> service.propose(
                    ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("already-bid"));

            verify(bidRepository, never()).save(any(BidEntity.class));
        }

        @Test
        @DisplayName("proposer sur son propre trajet remonte 409 cannot-bid-own-announcement")
        void propose_onOwnAnnouncement_throws409() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING"))
                    .thenThrow(new YadonyBusinessException(HttpStatus.CONFLICT,
                            "cannot-bid-own-announcement", "Cannot Bid Own Announcement",
                            "Vous ne pouvez pas faire une demande sur votre propre annonce"));

            assertThatThrownBy(() -> service.propose(
                    ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("cannot-bid-own-announcement"));
        }

        @Test
        @DisplayName("les articles hors grille sont persistés avec leur montant unitaire")
        void propose_withCustomItems_persistsUnitAmounts() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            when(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.CASH);
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            stubSavedBid();

            service.propose(ANNOUNCEMENT_ID, SENDER_UID,
                    buildStartRequest(new BigDecimal("45.00"),
                            List.of(new BidCustomItemRequest("Tapis", 2, new BigDecimal("12.50"))), null),
                    httpRequest);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<BidCustomItemEntity>> captor = ArgumentCaptor.forClass(List.class);
            verify(customItemRepository).saveAll(captor.capture());
            assertThat(captor.getValue()).hasSize(1);
            BidCustomItemEntity item = captor.getValue().get(0);
            assertThat(item.getLabel()).isEqualTo("Tapis");
            assertThat(item.getQuantity()).isEqualTo(2);
            assertThat(item.getAmountEur()).isEqualByComparingTo("12.50");
            assertThat(item.getBidId()).isEqualTo(BID_ID);
        }

        @Test
        @DisplayName("une proposition sans poids, sans article de grille ni hors grille est refusée")
        void propose_emptyBid_throws422() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");

            BidNegotiationStartRequest empty = new BidNegotiationStartRequest(
                    null, "Vêtements", "CLOTHING", "Fatou Sarr", "+221701234567", true,
                    "CASH", null, null, null, new BigDecimal("45.00"), null, null);

            assertThatThrownBy(() -> service.propose(ANNOUNCEMENT_ID, SENDER_UID, empty, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("bid-empty"));
        }

        @Test
        @DisplayName("proposer sur un trajet déjà parti → 409 negotiation-closed")
        void propose_onDepartedTrip_throws409() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setDepartureDate(LocalDate.now(ZoneOffset.UTC).minusDays(1));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> service.propose(
                    ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("negotiation-closed"));
        }

        @Test
        @DisplayName("proposition en MOBILE_MONEY → bid NEGOTIATING en mobile money, numéro payeur enregistré")
        void propose_mobileMoney_createsBidWithPayer() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCurrency("XOF");

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            when(bidService.resolvePaymentMethodFor(announcement, "MOBILE_MONEY"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            stubSavedBid();

            BidNegotiationStartRequest request = new BidNegotiationStartRequest(
                    new BigDecimal("5.0"), "Vêtements", "CLOTHING",
                    "Fatou Sarr", "+221701234567", true,
                    "MOBILE_MONEY", "+221701234567", "SN", null,
                    new BigDecimal("45.00"), null, null);

            BidNegotiationResponse response =
                    service.propose(ANNOUNCEMENT_ID, SENDER_UID, request, httpRequest);

            ArgumentCaptor<BidEntity> bidCaptor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(bidCaptor.capture());
            BidEntity saved = bidCaptor.getValue();
            assertThat(saved.getStatus()).isEqualTo(BidStatus.NEGOTIATING);
            assertThat(saved.getPaymentMethod())
                    .isEqualTo(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
            // Même règle de numéro payeur que l'offre directe, partagée par BidService.
            verify(bidService).applyMobileMoneyPayer(saved, "+221701234567", "SN");
            assertThat(response.paymentMethod()).isEqualTo("MOBILE_MONEY");
            // Le fil n'est pas une réservation : aucun paiement ni capacité avant l'accord.
            verifyNoInteractions(mobileMoneyPort);
        }

        @Test
        @DisplayName("proposition en espèces → aucun numéro payeur mobile money")
        void propose_cash_doesNotApplyMobileMoneyPayer() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcement));
            when(bidService.assertCanBidOn(sender, announcement, "CLOTHING")).thenReturn("CLOTHING");
            when(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .thenReturn(com.yadony.api.payments.cash.PaymentMethod.CASH);
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            stubSavedBid();

            BidNegotiationResponse response = service.propose(
                    ANNOUNCEMENT_ID, SENDER_UID, buildStartRequest(new BigDecimal("45.00")), httpRequest);

            verify(bidService, never()).applyMobileMoneyPayer(any(), any(), any());
            assertThat(response.paymentMethod()).isEqualTo("CASH");
        }
    }

    // ─── counter ────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("counter")
    class Counter {

        @Test
        @DisplayName("contre-offrir alors qu'on a parlé en dernier → 409 not-your-turn")
        void counter_bySameAuthor_throws409() {
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildNegotiatingBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));

            assertThatThrownBy(() -> service.counter(BID_ID, SENDER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null)))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("not-your-turn");
                    });

            verify(messageRepository, never()).save(any());
        }

        @Test
        @DisplayName("contre-offre de l'autre partie → round incrémenté, message COUNTER")
        void counter_byOtherParty_incrementsRound() {
            BidEntity bid = buildNegotiatingBid();
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), "Je propose 40"));

            assertThat(bid.getNegotiationRound()).isEqualTo(2);

            ArgumentCaptor<BidNegotiationMessageEntity> msgCaptor =
                    ArgumentCaptor.forClass(BidNegotiationMessageEntity.class);
            verify(messageRepository).save(msgCaptor.capture());
            assertThat(msgCaptor.getValue().getKind()).isEqualTo(BidNegotiationMessageKind.COUNTER);
            assertThat(msgCaptor.getValue().getProposedGrossEur()).isEqualByComparingTo("40.00");
            assertThat(msgCaptor.getValue().getAuthorId()).isEqualTo(TRAVELER_ID);

            verify(auditService).log(eq("BID"), eq(BID_ID), eq("BID_NEGOTIATION_COUNTERED"),
                    eq(TRAVELER_ID), anyMap());
            assertThat(response.round()).isEqualTo(2);
            assertThat(response.proposedGrossEur()).isEqualByComparingTo("40.00");
        }

        @Test
        @DisplayName("au plafond de tours → 409 negotiation-round-limit-reached")
        void counter_atRoundLimit_throws409() {
            BidEntity bid = buildNegotiatingBid();
            bid.setNegotiationRound(3);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));

            assertThatThrownBy(() -> service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null)))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("negotiation-round-limit-reached");
                    });
        }

        /** Seul événement du fil publié par l'action, parmi tous ceux publiés. */
        private BidNegotiationMessagePostedEvent postedEvent() {
            ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher, org.mockito.Mockito.atLeastOnce()).publishEvent(events.capture());
            return events.getAllValues().stream()
                    .filter(BidNegotiationMessagePostedEvent.class::isInstance)
                    .map(BidNegotiationMessagePostedEvent.class::cast)
                    .reduce((a, b) -> { throw new AssertionError("plusieurs événements du fil"); })
                    .orElseThrow(() -> new AssertionError("aucun événement du fil"));
        }

        /** Fil d'une commande en ligne au tour {@code round}, dernier message de l'expéditeur. */
        private BidEntity stubShoppingThreadForTravelerCounter(int round) {
            BidEntity bid = buildNegotiatingBid();
            bid.setParcelKind(ParcelKind.SHOPPING);
            bid.setNegotiationRound(round);
            service.setShoppingGate(org.mockito.Mockito.mock(ShoppingGate.class));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            return bid;
        }

        @Test
        @DisplayName("fil shopping au-delà du plafond de tours → contre-offre acceptée, jauge sans limite")
        void shoppingCounterBeyondRoundLimitAllowed() {
            BidEntity bid = stubShoppingThreadForTravelerCounter(7);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null));

            assertThat(bid.getNegotiationRound()).isEqualTo(8);
            assertThat(response.roundsLimited()).isFalse();
            assertThat(response.maxRounds()).isEqualTo(9);
            assertThat(response.expiresAt()).isNotNull();
        }

        @Test
        @DisplayName("fil shopping : 20 messages de l'auteur dans l'heure → 429 negotiation-rate-limited, rien d'écrit")
        void shoppingCounterRateLimited() {
            stubShoppingThreadForTravelerCounter(2);
            when(messageRepository.countByBidIdAndAuthorIdAndCreatedAtAfter(eq(BID_ID), eq(TRAVELER_ID),
                    any(LocalDateTime.class))).thenReturn(20L);

            assertThatThrownBy(() -> service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null)))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        assertThat(ex.getErrorCode()).isEqualTo("negotiation-rate-limited");
                    });
            verify(messageRepository, never()).save(any());
        }

        @Test
        @DisplayName("commande en ligne en espèces : l'événement du fil porte « espèces à la livraison » (push en tête)")
        void shoppingCashCounterEventCarriesCashOnDelivery() {
            BidEntity bid = stubShoppingThreadForTravelerCounter(2);
            bid.setPaymentMethod(PaymentMethod.CASH);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            service.counter(BID_ID, TRAVELER_UID, new BidNegotiationCounterRequest(new BigDecimal("40.00"), null));

            assertThat(postedEvent().cashOnDelivery()).isTrue();
        }

        @Test
        @DisplayName("commande en ligne payée par carte : l'événement du fil ne dit pas « espèces »")
        void shoppingCardCounterEventIsNotCash() {
            BidEntity bid = stubShoppingThreadForTravelerCounter(2);
            bid.setPaymentMethod(PaymentMethod.STRIPE);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            service.counter(BID_ID, TRAVELER_UID, new BidNegotiationCounterRequest(new BigDecimal("40.00"), null));

            assertThat(postedEvent().cashOnDelivery()).isFalse();
        }

        @Test
        @DisplayName("fil ordinaire : jauge limitée, aucun comptage de messages")
        void ordinaryCounterKeepsRoundsLimited() {
            BidEntity bid = buildNegotiatingBid();
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null));

            assertThat(response.roundsLimited()).isTrue();
            assertThat(response.maxRounds()).isEqualTo(3);
            assertThat(response.shoppingPurchaser()).isNull();
            verify(messageRepository, never()).countByBidIdAndAuthorIdAndCreatedAtAfter(any(), any(), any());
        }

        @Test
        @DisplayName("un fil qui n'est plus en négociation → 409 negotiation-closed")
        void counter_onClosedThread_throws409() {
            BidEntity bid = buildNegotiatingBid();
            bid.setStatus(BidStatus.REJECTED);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));

            assertThatThrownBy(() -> service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null)))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("negotiation-closed"));
        }

        @Test
        @DisplayName("après la date de départ, plus aucune contre-offre → 409 negotiation-closed")
        void counter_afterDeparture_throws409() {
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setDepartureDate(LocalDate.now(ZoneOffset.UTC).minusDays(1));

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildNegotiatingBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null)))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("negotiation-closed"));
        }

        @Test
        @DisplayName("date limite de dépôt passée → plus de contre-offre, 409 handover-deadline-passed (FLUTTER-GA)")
        void counter_afterHandoverDeadline_throws409() {
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setTimezone("Europe/Paris");
            announcement.setHandoverDeadline(LocalDateTime.now(ZoneOffset.UTC).minusDays(1));

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildNegotiatingBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null)))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("handover-deadline-passed"));
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("date limite de dépôt passée → plus d'accord, 409 handover-deadline-passed (FLUTTER-GA)")
        void accept_afterHandoverDeadline_throws409() {
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setTimezone("Europe/Paris");
            announcement.setHandoverDeadline(LocalDateTime.now(ZoneOffset.UTC).minusDays(1));

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildNegotiatingBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> service.accept(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("handover-deadline-passed"));
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("un tiers ne peut pas contre-offrir → 403")
        void counter_byThirdParty_throws403() {
            when(userRepository.findByFirebaseUid(THIRD_UID)).thenReturn(Optional.of(buildThirdParty()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildNegotiatingBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));

            assertThatThrownBy(() -> service.counter(BID_ID, THIRD_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null)))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));
        }
    }

    // ─── FLUTTER-NS : le voyageur voit et saisit son net ─────────────────────────

    @Nested
    @DisplayName("counter / lecture — net du voyageur (FLUTTER-NS)")
    class TravelerNet {

        private BidEntity stubThread(String callerUid, UserEntity caller, UUID lastAuthor, String lastGross) {
            BidEntity bid = buildNegotiatingBid();
            bid.setCommissionRate(new BigDecimal("0.12"));
            when(userRepository.findByFirebaseUid(callerUid)).thenReturn(Optional.of(caller));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(lastAuthor, lastGross)));
            return bid;
        }

        @Test
        @DisplayName("contre-offre du voyageur en net → brut déduit au taux figé, net retrouvé à l'identique")
        void travelerCounterInNet_isConvertedToGross() {
            stubThread(TRAVELER_UID, buildTraveler(), SENDER_ID, "45.00");
            lenient().when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(null, "Je veux 35 net", new BigDecimal("35.00")));

            ArgumentCaptor<BidNegotiationMessageEntity> msg = ArgumentCaptor.forClass(BidNegotiationMessageEntity.class);
            verify(messageRepository).save(msg.capture());
            // 35 × 1,12 = 39,20 ; 39,20 / 1,12 = 35,00.
            assertThat(msg.getValue().getProposedGrossEur()).isEqualByComparingTo("39.20");
            assertThat(response.proposedGrossEur()).isEqualByComparingTo("39.20");
            assertThat(response.netEur()).isEqualByComparingTo("35.00");
            assertThat(response.commissionRate()).isEqualByComparingTo("0.12");
            verify(auditService).log(eq("BID"), eq(BID_ID), eq("BID_NEGOTIATION_COUNTERED"), eq(TRAVELER_ID),
                    argThat(m -> "35.00".equals(m.get("proposedNetEur")) && "39.20".equals(m.get("proposedGrossEur"))));
        }

        @Test
        @DisplayName("l'expéditeur ne peut pas proposer en net → 422 counter-net-traveler-only")
        void senderCounterInNet_isRefused() {
            stubThread(SENDER_UID, buildSender(), TRAVELER_ID, "45.00");

            assertThatThrownBy(() -> service.counter(BID_ID, SENDER_UID,
                    new BidNegotiationCounterRequest(null, null, new BigDecimal("35.00"))))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("counter-net-traveler-only");
                    });
            verify(messageRepository, never()).save(any());
        }

        @Test
        @DisplayName("brut et net ensemble → 422 counter-amount-ambiguous")
        void bothAmounts_areRefused() {
            stubThread(TRAVELER_UID, buildTraveler(), SENDER_ID, "45.00");

            assertThatThrownBy(() -> service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null, new BigDecimal("35.00"))))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("counter-amount-ambiguous"));
        }

        @Test
        @DisplayName("aucun montant → 422 counter-amount-required")
        void noAmount_isRefused() {
            stubThread(TRAVELER_UID, buildTraveler(), SENDER_ID, "45.00");

            assertThatThrownBy(() -> service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(null, null, null)))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("counter-amount-required"));
        }

        @Test
        @DisplayName("contre-offre en brut égale à la dernière proposition → 422 counter-same-amount")
        void sameGrossAsLast_isRefused() {
            stubThread(SENDER_UID, buildSender(), TRAVELER_ID, "45.00");

            assertThatThrownBy(() -> service.counter(BID_ID, SENDER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("45"), null)))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("counter-same-amount");
                    });
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("contre-offre en net retombant sur le brut de la dernière proposition → 422 counter-same-amount")
        void netMatchingLastGross_isRefused() {
            stubThread(TRAVELER_UID, buildTraveler(), SENDER_ID, "39.20");

            assertThatThrownBy(() -> service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(null, null, new BigDecimal("35.00"))))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("counter-same-amount"));
        }

        @Test
        @DisplayName("fil en franc CFA : brut entier, net ≥ net demandé")
        void travelerCounterInNet_xof_roundsGrossToWholeFrancs() {
            BidEntity bid = stubThread(TRAVELER_UID, buildTraveler(), SENDER_ID, "30000");
            bid.setCurrency("XOF");
            stubSavedBid();

            service.counter(BID_ID, TRAVELER_UID,
                    new BidNegotiationCounterRequest(null, null, new BigDecimal("25001")));

            ArgumentCaptor<BidNegotiationMessageEntity> msg = ArgumentCaptor.forClass(BidNegotiationMessageEntity.class);
            verify(messageRepository).save(msg.capture());
            // 25 001 × 1,12 = 28 001,12 → 28 002 F CFA (plus petit entier dont le net ≥ 25 001).
            assertThat(msg.getValue().getProposedGrossEur()).isEqualByComparingTo("28002");
            assertThat(msg.getValue().getProposedGrossEur().scale()).isZero();
        }

        @Test
        @DisplayName("lecture : chaque message porte son net pour le voyageur, jamais pour l'expéditeur")
        void messagesCarryNet_forTravelerOnly() {
            BidEntity bid = buildNegotiatingBid();
            bid.setCommissionRate(new BigDecimal("0.12"));
            BidNegotiationMessageEntity proposal = lastMessageFrom(SENDER_ID, "44.80");
            BidNegotiationMessageEntity text = BidNegotiationMessageEntity.create(
                    BID_ID, TRAVELER_ID, BidNegotiationMessageKind.REJECT, null, null);
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findByBidIdOrderByCreatedAtAsc(BID_ID)).thenReturn(List.of(proposal, text));

            BidNegotiationResponse traveler = service.thread(BID_ID, TRAVELER_UID);
            BidNegotiationResponse sender = service.thread(BID_ID, SENDER_UID);

            assertThat(traveler.messages().get(0).proposedNetEur()).isEqualByComparingTo("40.00");
            assertThat(traveler.messages().get(1).proposedNetEur()).isNull();
            assertThat(sender.messages().get(0).proposedNetEur()).isNull();
            assertThat(sender.commissionRate()).isNull();
        }
    }

    // ─── accept ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("accept")
    class Accept {

        @Test
        @DisplayName("accord et contre-offre : fil verrouillé (UPDATE neutre) AVANT sa lecture")
        void acceptAndCounter_lockTheThreadBeforeReadingIt() {
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildNegotiatingBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));

            assertThatThrownBy(() -> service.accept(BID_ID, SENDER_UID)).isInstanceOf(YadonyBusinessException.class);
            assertThatThrownBy(() -> service.counter(BID_ID, SENDER_UID,
                    new BidNegotiationCounterRequest(new BigDecimal("40.00"), null)))
                    .isInstanceOf(YadonyBusinessException.class);

            InOrder order = org.mockito.Mockito.inOrder(bidRepository);
            order.verify(bidRepository).lockForUpdate(BID_ID);
            order.verify(bidRepository).findById(BID_ID);
            order.verify(bidRepository).lockForUpdate(BID_ID);
            order.verify(bidRepository).findById(BID_ID);
        }

        @Test
        @DisplayName("accepter sa propre proposition → 409 not-your-turn")
        void accept_bySameAuthor_throws409() {
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildNegotiatingBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));

            assertThatThrownBy(() -> service.accept(BID_ID, SENDER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("not-your-turn"));
        }

        @Test
        @DisplayName("accord → brut et net figés, statut AWAITING_PAYMENT, audit")
        void accept_valid_freezesPriceAndMovesToAwaitingPayment() {
            BidEntity bid = buildNegotiatingBid();
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.accept(BID_ID, TRAVELER_UID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.AWAITING_PAYMENT);
            assertThat(bid.getNegotiatedGrossEur()).isEqualByComparingTo("45.00");
            assertThat(bid.getNegotiatedNetEur()).isEqualByComparingTo("42.86");
            assertThat(bid.getAwaitingPaymentExpiresAt()).isNotNull();

            ArgumentCaptor<BidNegotiationMessageEntity> msgCaptor =
                    ArgumentCaptor.forClass(BidNegotiationMessageEntity.class);
            verify(messageRepository).save(msgCaptor.capture());
            assertThat(msgCaptor.getValue().getKind()).isEqualTo(BidNegotiationMessageKind.ACCEPT);

            verify(auditService).log(eq("BID"), eq(BID_ID), eq("BID_NEGOTIATION_ACCEPTED"),
                    eq(TRAVELER_ID), anyMap());
            assertThat(response.status()).isEqualTo("AWAITING_PAYMENT");
        }

        @Test
        @DisplayName("le taux utilisé est celui figé sur le bid, jamais une nouvelle résolution")
        void accept_usesSnapshottedCommissionRate() {
            BidEntity bid = buildNegotiatingBid();
            bid.setCommissionRate(new BigDecimal("0.05"));

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            service.accept(BID_ID, TRAVELER_UID);

            // 45,00 à 5 % = 42,86 net ; à 50 % ce serait 30,00 : la valeur prouve
            // que le résolveur n'a pas été rappelé après la première proposition.
            assertThat(bid.getNegotiatedNetEur()).isEqualByComparingTo("42.86");
            verifyNoInteractions(commissionRateResolver);
        }

        /**
         * Un accord en ESPÈCES n'a aucun paiement en ligne à attendre : le laisser en
         * {@code AWAITING_PAYMENT} le condamnait à être soft-deleté par
         * {@code AwaitingPaymentCleanupScheduler} sans qu'aucun écran ne puisse le
         * débloquer. Il rejoint donc le chemin d'un bid cash ordinaire : {@code PENDING},
         * puis {@code POST /bids/{id}/accept-with-commission} côté voyageur.
         */
        @Test
        @DisplayName("accord en espèces → PENDING, pas d'attente de paiement en ligne")
        void accept_cashBid_joinsClassicCashPath() {
            BidEntity bid = buildNegotiatingBid();
            bid.setPaymentMethod(PaymentMethod.CASH);
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.accept(BID_ID, TRAVELER_UID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
            assertThat(bid.getAwaitingPaymentExpiresAt()).isNull();
            // Le prix reste figé : c'est lui qui sert de base à la commission voyageur.
            assertThat(bid.getNegotiatedGrossEur()).isEqualByComparingTo("45.00");
            assertThat(bid.getNegotiatedNetEur()).isEqualByComparingTo("42.86");
            assertThat(response.status()).isEqualTo("PENDING");
        }

        /**
         * L'accord entre dans la file d'attente du voyageur à l'instant de
         * l'acceptation, pas à l'ouverture du fil. Sans ce repère, un fil de plus de
         * 24 h — le cas nominal, la fenêtre d'inactivité étant de 72 h — voyait son
         * accord annulé par {@code BidTimeoutScheduler} au tick suivant.
         */
        @Test
        @DisplayName("accord en espèces → l'horloge du timeout voyageur repart de l'accord")
        void accept_cashBid_restartsTravelerResponseClock() {
            BidEntity bid = buildNegotiatingBid();
            bid.setPaymentMethod(PaymentMethod.CASH);
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1);
            service.accept(BID_ID, TRAVELER_UID);

            assertThat(bid.getPendingSince())
                    .describedAs("le compte à rebours « demande sans réponse » repart de l'accord")
                    .isAfter(before);
        }

        @Test
        @DisplayName("accord en mobile money → acceptBid mène le bid à AWAITING_PAYMENT (capacité réservée)")
        void accept_mobileMoneyBid_delegatesToMobileMoneyAcceptance() {
            BidEntity bid = buildNegotiatingBid();
            bid.setPaymentMethod(PaymentMethod.MOBILE_MONEY);
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            // Contre-proposition du voyageur, acceptée par l'expéditeur : l'accord vaut
            // acceptation du voyageur, sans second geste de sa part.
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(TRAVELER_ID, "45.00")));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            stubSavedBid();
            // acceptBid (vrai service) relit le bid en PENDING : le statut doit être posé
            // AVANT l'appel, sinon il répond 409 invalid-status.
            List<BidStatus> statusSeenByAcceptBid = new ArrayList<>();
            doAnswer(inv -> {
                statusSeenByAcceptBid.add(bid.getStatus());
                bid.setStatus(BidStatus.AWAITING_PAYMENT);
                return null;
            }).when(mobileMoneyPort).acceptAgreement(BID_ID, TRAVELER_ID);

            BidNegotiationResponse response = service.accept(BID_ID, SENDER_UID);

            assertThat(statusSeenByAcceptBid).containsExactly(BidStatus.PENDING);
            assertThat(bid.getNegotiatedGrossEur()).isEqualByComparingTo("45.00");
            assertThat(response.status()).isEqualTo("AWAITING_PAYMENT");
            assertThat(response.paymentMethod()).isEqualTo("MOBILE_MONEY");
            InOrder order = inOrder(bidRepository, mobileMoneyPort);
            order.verify(bidRepository).save(bid);
            order.verify(mobileMoneyPort).acceptAgreement(BID_ID, TRAVELER_ID);
            // Pas de file « demande à traiter » côté voyageur : il a déjà accepté le prix.
            verify(eventPublisher, never()).publishEvent(any(CashBidCreatedEvent.class));
        }

        @Test
        @DisplayName("accord en mobile money refusé par le rail → erreur propagée, aucun message d'accord")
        void accept_mobileMoneyBid_refusedByAcceptBid_abortsAgreement() {
            BidEntity bid = buildNegotiatingBid();
            bid.setPaymentMethod(PaymentMethod.MOBILE_MONEY);
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            stubSavedBid();
            doThrow(new YadonyBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                            "mobile-money-account-required", "Mobile Money Account Required", "x"))
                    .when(mobileMoneyPort).acceptAgreement(BID_ID, TRAVELER_ID);

            assertThatThrownBy(() -> service.accept(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("mobile-money-account-required"));

            verify(messageRepository, never()).save(any(BidNegotiationMessageEntity.class));
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("accord par carte → rail mobile money jamais appelé, mode exposé")
        void accept_cardBid_neverTouchesMobileMoney() {
            BidEntity bid = buildNegotiatingBid();
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.accept(BID_ID, TRAVELER_UID);

            verifyNoInteractions(mobileMoneyPort);
            assertThat(response.paymentMethod()).isEqualTo("STRIPE");
        }

        @Test
        @DisplayName("accord par carte → aucune entrée dans la file du voyageur")
        void accept_cardBid_doesNotEnterTravelerQueue() {
            BidEntity bid = buildNegotiatingBid();
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            service.accept(BID_ID, TRAVELER_UID);

            // AWAITING_PAYMENT n'est pas ramassé par BidTimeoutScheduler (qui ne
            // regarde que PENDING) : c'est AwaitingPaymentCleanupScheduler qui s'en
            // charge, sur awaitingPaymentExpiresAt.
            assertThat(bid.getPendingSince()).isNull();
            assertThat(bid.getAwaitingPaymentExpiresAt()).isNotNull();
        }

        @Test
        @DisplayName("accord en espèces → le voyageur est notifié comme pour une demande cash")
        void accept_cashBid_notifiesTravelerLikeAFreshCashBid() {
            BidEntity bid = buildNegotiatingBid();
            bid.setPaymentMethod(PaymentMethod.CASH);
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(TRAVELER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.accept(BID_ID, SENDER_UID);

            ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher, atLeastOnce()).publishEvent(events.capture());
            assertThat(events.getAllValues())
                    .filteredOn(CashBidCreatedEvent.class::isInstance)
                    .singleElement()
                    .satisfies(e -> {
                        CashBidCreatedEvent cash = (CashBidCreatedEvent) e;
                        assertThat(cash.bidId()).isEqualTo(BID_ID);
                        assertThat(cash.travelerId()).isEqualTo(TRAVELER_ID);
                        assertThat(cash.senderId()).isEqualTo(SENDER_ID);
                        // FLUTTER-H7 : accord négocié, échéance = celle du scheduler.
                        assertThat(cash.negotiated()).isTrue();
                        assertThat(cash.commissionDueBy()).isEqualTo(BidTimeoutScheduler.deadlineFor(
                                bid.getPendingSince(), buildAnnouncement().getDepartureDate()));
                    });
            // Le fil expose la même échéance, pour le compte à rebours de l'app.
            assertThat(response.commissionDueBy()).isEqualTo(BidTimeoutScheduler.deadlineFor(
                    bid.getPendingSince(), buildAnnouncement().getDepartureDate()));
        }

        @Test
        @DisplayName("accord par carte → aucun événement cash, on reste en AWAITING_PAYMENT")
        void accept_cardBid_publishesNoCashEvent() {
            BidEntity bid = buildNegotiatingBid();
            bid.setPaymentMethod(PaymentMethod.STRIPE);
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.accept(BID_ID, TRAVELER_UID);
            assertThat(response.commissionDueBy()).isNull();

            assertThat(bid.getStatus()).isEqualTo(BidStatus.AWAITING_PAYMENT);
            ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher, atLeastOnce()).publishEvent(events.capture());
            assertThat(events.getAllValues()).noneMatch(CashBidCreatedEvent.class::isInstance);
        }
    }

    // ─── reject / cancel ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("reject et cancel")
    class RejectAndCancel {

        @Test
        @DisplayName("reject → statut NEGOTIATION_CLOSED et message REJECT")
        void reject_closesThread() {
            BidEntity bid = buildNegotiatingBid();
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            stubSavedBid();

            BidNegotiationResponse response = service.reject(BID_ID, TRAVELER_UID);

            // NEGOTIATION_CLOSED et pas REJECTED : un fil refusé n'a jamais été une
            // réservation. Sous REJECTED il comptait comme un refus de colis du
            // voyageur dans son taux d'acceptation, même quand c'est l'expéditeur
            // qui refusait le prix.
            assertThat(bid.getStatus()).isEqualTo(BidStatus.NEGOTIATION_CLOSED);
            ArgumentCaptor<BidNegotiationMessageEntity> msgCaptor =
                    ArgumentCaptor.forClass(BidNegotiationMessageEntity.class);
            verify(messageRepository).save(msgCaptor.capture());
            assertThat(msgCaptor.getValue().getKind()).isEqualTo(BidNegotiationMessageKind.REJECT);
            // Le geste (refus / retrait) reste distingué par l'action d'audit.
            verify(auditService).log(eq("BID"), eq(BID_ID), eq("BID_NEGOTIATION_REJECTED"),
                    eq(TRAVELER_ID), anyMap());
            assertThat(response.status()).isEqualTo("NEGOTIATION_CLOSED");
        }

        @Test
        @DisplayName("cancel par l'expéditeur → statut NEGOTIATION_CLOSED et audit")
        void cancel_bySender_cancelsThread() {
            BidEntity bid = buildNegotiatingBid();
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            stubSavedBid();

            service.cancel(BID_ID, SENDER_UID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.NEGOTIATION_CLOSED);
            verify(auditService).log(eq("BID"), eq(BID_ID), eq("BID_NEGOTIATION_CANCELLED"),
                    eq(SENDER_ID), anyMap());
        }

        @Test
        @DisplayName("cancel par un tiers → 403")
        void cancel_byThirdParty_throws403() {
            when(userRepository.findByFirebaseUid(THIRD_UID)).thenReturn(Optional.of(buildThirdParty()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildNegotiatingBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));

            assertThatThrownBy(() -> service.cancel(BID_ID, THIRD_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));

            verify(bidRepository, never()).save(any(BidEntity.class));
        }
    }

    // ─── lecture ────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("thread, markRead et myNegotiations")
    class Reading {

        @Test
        @DisplayName("le voyageur voit son net, jamais l'expéditeur")
        void thread_travelerSeesNet_senderSeesGrossAndCommission() {
            BidEntity bid = buildNegotiatingBid();
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.of(lastMessageFrom(SENDER_ID, "45.00")));

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            BidNegotiationResponse travelerView = service.thread(BID_ID, TRAVELER_UID);
            assertThat(travelerView.netEur()).isEqualByComparingTo("42.86");
            assertThat(travelerView.proposedGrossEur()).isEqualByComparingTo("45.00");
            assertThat(travelerView.myTurn()).isTrue();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            BidNegotiationResponse senderView = service.thread(BID_ID, SENDER_UID);
            assertThat(senderView.netEur()).isNull();
            assertThat(senderView.proposedGrossEur()).isEqualByComparingTo("45.00");
            assertThat(senderView.commissionEur()).isEqualByComparingTo("2.14");
            assertThat(senderView.myTurn()).isFalse();

            assertThat(travelerView.role()).isEqualTo("TRAVELER");
            assertThat(senderView.role()).isEqualTo("SENDER");

            // FLUTTER-G8 : chacun reçoit l'identifiant de l'AUTRE, pour ouvrir son profil.
            assertThat(travelerView.counterpartyId()).isEqualTo(SENDER_ID);
            assertThat(senderView.counterpartyId()).isEqualTo(TRAVELER_ID);
        }

        /**
         * Le rôle ne se déduit pas de la présence d'un montant.
         *
         * <p>Le client lisait {@code netEur != null} pour savoir s'il affichait la vue
         * voyageur. Or les deux montants sont tus tant qu'aucun brut n'a été proposé :
         * le même {@code null} disait alors « tu es l'expéditeur ». Un voyageur ouvrant
         * un fil sans montant se voyait servir la vue d'en face.
         */
        @Test
        @DisplayName("le rôle reste juste même sans aucun montant proposé")
        void thread_roleIsExplicit_evenWithoutAnyAmount() {
            BidEntity bid = buildNegotiatingBid();
            bid.setNegotiatedGrossEur(null);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            // Aucun message : rien ne porte de brut, donc netEur ET commissionEur sont nuls.
            when(messageRepository.findFirstByBidIdOrderByCreatedAtDesc(BID_ID))
                    .thenReturn(Optional.empty());
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

            BidNegotiationResponse travelerView = service.thread(BID_ID, TRAVELER_UID);

            assertThat(travelerView.netEur()).isNull();
            assertThat(travelerView.commissionEur()).isNull();
            assertThat(travelerView.role())
                    .describedAs("netEur nul ne veut pas dire « expéditeur »")
                    .isEqualTo("TRAVELER");
        }

        @Test
        @DisplayName("un tiers ne peut pas lire le fil → 403")
        void thread_byThirdParty_throws403() {
            when(userRepository.findByFirebaseUid(THIRD_UID)).thenReturn(Optional.of(buildThirdParty()));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildNegotiatingBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));

            assertThatThrownBy(() -> service.thread(BID_ID, THIRD_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));
        }

        @Test
        @DisplayName("markRead pose la date de lecture du bon côté")
        void markRead_setsTheRightSide() {
            BidEntity bid = buildNegotiatingBid();
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));

            service.markRead(BID_ID, SENDER_UID);
            assertThat(bid.getSenderLastReadAt()).isNotNull();
            assertThat(bid.getTravelerLastReadAt()).isNull();

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            service.markRead(BID_ID, TRAVELER_UID);
            assertThat(bid.getTravelerLastReadAt()).isNotNull();
        }

        @Test
        @DisplayName("myNegotiations renvoie le rôle du demandeur et le montant courant")
        void myNegotiations_returnsRoleAndAmount() {
            BidEntity bid = buildNegotiatingBid();
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findNegotiationsForUser(SENDER_ID)).thenReturn(List.of(bid));
            when(announcementRepository.findAllById(Set.of(ANNOUNCEMENT_ID)))
                    .thenReturn(List.of(buildAnnouncement()));
            when(messageRepository.findLatestByBidIdIn(List.of(BID_ID)))
                    .thenReturn(List.of(lastMessageFrom(TRAVELER_ID, "40.00")));
            when(userRepository.findAllById(Set.of(TRAVELER_ID))).thenReturn(List.of(buildTraveler()));

            List<BidNegotiationSummaryResponse> list = service.myNegotiations(SENDER_UID, false);

            assertThat(list).hasSize(1);
            BidNegotiationSummaryResponse row = list.get(0);
            assertThat(row.bidId()).isEqualTo(BID_ID);
            assertThat(row.role()).isEqualTo("SENDER");
            assertThat(row.proposedGrossEur()).isEqualByComparingTo("40.00");
            assertThat(row.myTurn()).isTrue();
            assertThat(row.hasUnread()).isTrue();
        }

        /**
         * FLUTTER-EA : un fil conclu dont le dernier message (ACCEPT) vient de l'autre partie
         * n'attend plus personne — même règle que le détail ({@code open && isMyTurn}).
         */
        @org.junit.jupiter.params.ParameterizedTest(name = "statut {0} → myTurn=false")
        @org.junit.jupiter.params.provider.EnumSource(value = BidStatus.class,
                names = {"PENDING", "AWAITING_PAYMENT"})
        void myNegotiations_concludedThread_isNeverMyTurn(BidStatus status) {
            BidEntity bid = buildNegotiatingBid();
            bid.setStatus(status);
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findNegotiationsForUser(SENDER_ID)).thenReturn(List.of(bid));
            when(announcementRepository.findAllById(Set.of(ANNOUNCEMENT_ID)))
                    .thenReturn(List.of(buildAnnouncement()));
            BidNegotiationMessageEntity accept = BidNegotiationMessageEntity.create(
                    BID_ID, TRAVELER_ID, BidNegotiationMessageKind.ACCEPT, new BigDecimal("40.00"), null);
            setId(accept, UUID.randomUUID());
            when(messageRepository.findLatestByBidIdIn(List.of(BID_ID)))
                    .thenReturn(List.of(accept));
            when(userRepository.findAllById(Set.of(TRAVELER_ID))).thenReturn(List.of(buildTraveler()));

            BidNegotiationSummaryResponse row = service.myNegotiations(SENDER_UID, false).get(0);

            assertThat(row.status()).isEqualTo(status.name());
            assertThat(row.myTurn()).isFalse();
        }

        /**
         * FLUTTER-HM : les fils conclus puis réglés ou clos remontent avec leur statut réel
         * (l'app les classe dans « Terminées »), et toute la liste se lit en trois requêtes
         * groupées, pas trois par ligne.
         */
        @org.junit.jupiter.params.ParameterizedTest(name = "statut {0} listé, lectures groupées")
        @org.junit.jupiter.params.provider.EnumSource(value = BidStatus.class,
                names = {"ACCEPTED", "HANDED_OVER", "ARRIVED", "NEGOTIATION_CLOSED"})
        void myNegotiations_terminalThread_isListedWithBatchedReads(BidStatus status) {
            BidEntity bid = buildNegotiatingBid();
            bid.setStatus(status);
            bid.setNegotiatedGrossEur(new BigDecimal("40.00"));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findNegotiationsForUser(TRAVELER_ID)).thenReturn(List.of(bid));
            when(announcementRepository.findAllById(Set.of(ANNOUNCEMENT_ID)))
                    .thenReturn(List.of(buildAnnouncement()));
            when(userRepository.findAllById(Set.of(SENDER_ID))).thenReturn(List.of(buildSender()));

            BidNegotiationSummaryResponse row = service.myNegotiations(TRAVELER_UID, false).get(0);

            assertThat(row.status()).isEqualTo(status.name());
            assertThat(row.role()).isEqualTo("TRAVELER");
            assertThat(row.myTurn()).isFalse();
            assertThat(row.hasUnread()).isFalse();
            assertThat(row.proposedGrossEur()).isEqualByComparingTo("40.00");
            assertThat(row.counterpartyName()).isEqualTo(buildSender().publicDisplayName());
            org.mockito.Mockito.verify(announcementRepository, org.mockito.Mockito.never()).findById(any());
            org.mockito.Mockito.verify(userRepository, org.mockito.Mockito.never()).findById(any());
            org.mockito.Mockito.verify(messageRepository, org.mockito.Mockito.never())
                    .findFirstByBidIdOrderByCreatedAtDesc(any());
        }

        @Test
        @DisplayName("myNegotiations sans aucun fil ne lit ni trajet, ni message, ni utilisateur")
        void myNegotiations_empty_skipsBatchReads() {
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findNegotiationsForUser(SENDER_ID)).thenReturn(List.of());

            assertThat(service.myNegotiations(SENDER_UID, false)).isEmpty();
            org.mockito.Mockito.verifyNoInteractions(announcementRepository, messageRepository);
        }

        @Test
        @DisplayName("un fil dont le trajet est introuvable est ignoré, contrepartie inconnue → nom par défaut")
        void myNegotiations_missingAnnouncementSkipped_unknownCounterpartDefaulted() {
            BidEntity orphan = buildNegotiatingBid();
            orphan.setAnnouncementId(UUID.randomUUID());
            BidEntity kept = buildNegotiatingBid();
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.findNegotiationsForUser(SENDER_ID)).thenReturn(List.of(orphan, kept));
            when(announcementRepository.findAllById(any())).thenReturn(List.of(buildAnnouncement()));

            List<BidNegotiationSummaryResponse> rows = service.myNegotiations(SENDER_UID, false);

            assertThat(rows).singleElement().satisfies(r ->
                    assertThat(r.counterpartyName()).isEqualTo(UserEntity.UNKNOWN_DISPLAY_NAME));
        }
    }
}
