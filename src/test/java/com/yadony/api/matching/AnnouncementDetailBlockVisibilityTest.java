package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.config.YadonyConfigProperties;
import com.yadony.api.favorites.FavoriteRepository;
import com.yadony.api.matching.dto.AnnouncementDetailResponse;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.auth.MobileMoneyPayoutStatus;
import com.yadony.api.matching.TravelerPayoutNetworksPort.PayoutNetwork;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.currency.ActiveCurrencyResolver;
import com.yadony.api.payments.currency.ExchangeRateService;
import com.yadony.api.requests.repository.NegotiationThreadRepository;
import com.yadony.api.requests.repository.PackageRequestRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Confidentialité v2 — GET /announcements/{id} face au masquage mutuel.
 *
 * <p>Le trajet d'un voyageur bloqué doit devenir introuvable pour le viewer, avec
 * exactement la même erreur qu'une annonce inexistante : un code ou un statut différent
 * (403) rendrait le blocage détectable par celui qui en fait l'objet.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AnnouncementService.getAnnouncementDetail — masquage des comptes bloqués")
class AnnouncementDetailBlockVisibilityTest {

    private static final UUID ANNOUNCEMENT_ID = UUID.randomUUID();
    private static final UUID TRAVELER_ID = UUID.randomUUID();
    private static final UUID VIEWER_ID = UUID.randomUUID();
    private static final String VIEWER_UID = "uid-viewer";

    @Mock private AnnouncementRepository announcementRepository;
    @Mock private BidRepository bidRepository;
    @Mock private UserRepository userRepository;
    @Mock private AuditService auditService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private PriceGridService priceGridService;
    @Mock private StorageService storageService;
    @Mock private BlockVisibility blockVisibility;
    @Mock private TravelerPayoutNetworksPort payoutNetworksPort;

    private AnnouncementService announcementService;

    @BeforeEach
    void initService() {
        YadonyConfigProperties config = new YadonyConfigProperties(null, null,
                new YadonyConfigProperties.Urgency(3), null);
        announcementService = new AnnouncementService(
                announcementRepository, bidRepository, userRepository,
                auditService, eventPublisher, config,
                com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3),
                priceGridService,
                mock(com.yadony.api.country.FlagService.class),
                storageService,
                mock(FavoriteRepository.class),
                mock(ActiveCurrencyResolver.class),
                mock(ExchangeRateService.class),
                mock(AnnouncementSearchMapper.class),
                mock(PackageRequestRepository.class),
                mock(NegotiationThreadRepository.class),
                mock(NotificationDispatcher.class),
                blockVisibility, mock(AnnouncementViewService.class), payoutNetworksPort,
                new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0),
                new com.yadony.api.matching.ranking.TripScoreCalculator(
                        new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0)),
                org.mockito.Mockito.mock(TravelerParcelsNetPort.class),
                org.mockito.Mockito.mock(com.yadony.api.matching.TransportModeGuard.class),
                org.mockito.Mockito.mock(com.yadony.api.likes.TripLikeService.class), org.mockito.Mockito.mock(TripStorePort.class));
    }

    private AnnouncementEntity activeAnnouncement() {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", ANNOUNCEMENT_ID);
        a.setTravelerId(TRAVELER_ID);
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
        a.setDeliveryAddressLabel("Aeroport LSS");
        a.setDeliveryLat(BigDecimal.valueOf(14.739));
        a.setDeliveryLng(BigDecimal.valueOf(-17.490));
        return a;
    }

    private UserEntity viewer() {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", VIEWER_ID);
        u.setFirebaseUid(VIEWER_UID);
        return u;
    }

    @Test
    @DisplayName("voyageur masqué → 404 identique à une annonce inexistante")
    void hiddenTraveler_returnsNotFound() {
        when(announcementRepository.findById(ANNOUNCEMENT_ID))
                .thenReturn(Optional.of(activeAnnouncement()));
        when(userRepository.findByFirebaseUid(VIEWER_UID)).thenReturn(Optional.of(viewer()));
        when(blockVisibility.isHidden(VIEWER_ID, TRAVELER_ID)).thenReturn(true);

        assertThatThrownBy(() -> announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, VIEWER_UID))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    YadonyBusinessException ex = (YadonyBusinessException) e;
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    // Même code que le trajet absent : le blocage reste indétectable.
                    assertThat(ex.getErrorCode()).isEqualTo("announcement-not-found");
                });
    }

    @Test
    @DisplayName("aucun blocage → le détail est retourné")
    void visibleTraveler_returnsDetail() {
        when(announcementRepository.findById(ANNOUNCEMENT_ID))
                .thenReturn(Optional.of(activeAnnouncement()));
        when(userRepository.findByFirebaseUid(VIEWER_UID)).thenReturn(Optional.of(viewer()));
        when(blockVisibility.isHidden(VIEWER_ID, TRAVELER_ID)).thenReturn(false);

        AnnouncementDetailResponse result =
                announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, VIEWER_UID);

        assertThat(result.departureCity()).isEqualTo("Paris");
        assertThat(result.status()).isEqualTo("ACTIVE");
        // Compteur de reports réservé au propriétaire du trajet.
        assertThat(result.remainingReschedules()).isNull();
    }

    @Test
    @DisplayName("viewer anonyme (aucun uid) → aucune résolution, aucun masquage")
    void anonymousViewer_returnsDetail() {
        when(announcementRepository.findById(ANNOUNCEMENT_ID))
                .thenReturn(Optional.of(activeAnnouncement()));

        AnnouncementDetailResponse result =
                announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, null);

        assertThat(result.status()).isEqualTo("ACTIVE");
        // Pas d'identité à confronter aux blocages : aucun aller-retour en base.
        verify(userRepository, never()).findByFirebaseUid(any());
        verify(blockVisibility).isHidden(null, TRAVELER_ID);
    }

    @Test
    @DisplayName("uid inconnu en base → viewer nul, annonce toujours visible")
    void unknownUid_returnsDetail() {
        when(announcementRepository.findById(ANNOUNCEMENT_ID))
                .thenReturn(Optional.of(activeAnnouncement()));
        when(userRepository.findByFirebaseUid("uid-inconnu")).thenReturn(Optional.empty());

        AnnouncementDetailResponse result =
                announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, "uid-inconnu");

        assertThat(result.status()).isEqualTo("ACTIVE");
        verify(blockVisibility).isHidden(null, TRAVELER_ID);
    }

    @Test
    @DisplayName("propriétaire du trajet → reports restants servis")
    void owner_seesRemainingReschedules() {
        AnnouncementEntity trip = activeAnnouncement();
        trip.setRescheduleCount(1);
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(trip));
        UserEntity owner = new UserEntity();
        org.springframework.test.util.ReflectionTestUtils.setField(owner, "id", TRAVELER_ID);
        when(userRepository.findByFirebaseUid("uid-owner")).thenReturn(Optional.of(owner));

        AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, "uid-owner");

        assertThat(result.remainingReschedules()).isEqualTo(1);
    }

    // ── Réseaux mobile money acceptés ────────────────────────────────────────────────────────

    private UserEntity travelerWithMobileMoney() {
        UserEntity t = new UserEntity();
        ReflectionTestUtils.setField(t, "id", TRAVELER_ID);
        t.setMobileMoneyStatus(MobileMoneyPayoutStatus.ACTIVE);
        t.setMobileMoneyCurrencyList(List.of("XOF"));
        return t;
    }

    private AnnouncementEntity mobileMoneyTrip(String currency) {
        AnnouncementEntity trip = activeAnnouncement();
        trip.setCurrency(currency);
        trip.setAcceptedPaymentMethods(Set.of(PaymentMethod.MOBILE_MONEY));
        return trip;
    }

    @Test
    @DisplayName("voyageur au compte de versement en XAF seulement → pas de mobile money sur son trajet XOF")
    void mobileMoneyTrip_travelerWithAnAccountInAnotherCurrency_offersNoMobileMoney() {
        UserEntity traveler = travelerWithMobileMoney();
        traveler.setMobileMoneyCurrencyList(List.of("XAF"));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(mobileMoneyTrip("XOF")));
        when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

        AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, null);

        assertThat(result.availablePaymentMethods()).doesNotContain(PaymentMethod.MOBILE_MONEY);
    }

    @Test
    @DisplayName("trajet XOF payable en mobile money → réseaux du voyageur, dans l'ordre d'ajout")
    void mobileMoneyTrip_listsTheTravelerNetworks() {
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(mobileMoneyTrip("XOF")));
        when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(travelerWithMobileMoney()));
        when(payoutNetworksPort.acceptedNetworks(TRAVELER_ID, "XOF")).thenReturn(List.of(
                new PayoutNetwork("ORANGE_CIV", "Orange Money", "ORANGE", "CI"),
                new PayoutNetwork("ORANGE_SEN", "Orange Money", "ORANGE", "SN")));

        AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, null);

        assertThat(result.availablePaymentMethods()).contains(PaymentMethod.MOBILE_MONEY);
        assertThat(result.acceptedMobileMoneyNetworks()).containsExactly(
                new PayoutNetwork("ORANGE_CIV", "Orange Money", "ORANGE", "CI"),
                new PayoutNetwork("ORANGE_SEN", "Orange Money", "ORANGE", "SN"));
    }

    @Test
    @DisplayName("mobile money indisponible (devise EUR) → liste vide, port jamais interrogé")
    void eurTrip_hasNoNetworks() {
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(mobileMoneyTrip("EUR")));
        when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(travelerWithMobileMoney()));

        AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, null);

        assertThat(result.availablePaymentMethods()).doesNotContain(PaymentMethod.MOBILE_MONEY);
        assertThat(result.acceptedMobileMoneyNetworks()).isNotNull().isEmpty();
        verifyNoInteractions(payoutNetworksPort);
    }

    @Test
    @DisplayName("voyageur sans compte actif → liste vide, jamais null ; fuseau de départ exposé (PROD-1R)")
    void travelerWithoutAccount_hasNoNetworks() {
        AnnouncementEntity trip = mobileMoneyTrip("XOF");
        trip.setTimezone("Africa/Abidjan");
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(trip));
        when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(new UserEntity()));

        AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, null);

        assertThat(result.departureTimezone()).isEqualTo("Africa/Abidjan");
        assertThat(result.acceptedMobileMoneyNetworks()).isNotNull().isEmpty();
        verifyNoInteractions(payoutNetworksPort);
    }

    @Test
    @DisplayName("les copies withCurrencyEditable et withConvertedPrices gardent les réseaux")
    void copies_carryTheNetworks() {
        var networks = List.of(new PayoutNetwork("MTN_MOMO_CMR", "MTN MoMo", "MTN", "CM"));
        AnnouncementDetailResponse base = new AnnouncementDetailResponse(
                ANNOUNCEMENT_ID, TRAVELER_ID, "Paris", "Douala", null, null, null, null, null, null, null, null,
                null, null, null, null, "ACTIVE", 0L, 0L, null, null, List.of(), List.of(), List.of(), null, false,
                null, null, null, List.of(), null, false, false, null, "XAF", null, false, Set.of(), null, null,
                null, null, null, null, null, networks, "Africa/Douala");

        assertThat(base.withCurrencyEditable(true).acceptedMobileMoneyNetworks()).isEqualTo(networks);
        // PROD-1R : le fuseau de départ survit à toutes les copies.
        assertThat(base.withCurrencyEditable(true).departureTimezone()).isEqualTo("Africa/Douala");
        assertThat(base.withConvertedPrices(null, null, "EUR", List.of()).departureTimezone()).isEqualTo("Africa/Douala");
        assertThat(base.withMobileMoneyNetworks(List.of()).departureTimezone()).isEqualTo("Africa/Douala");
        assertThat(base.withDepartureTimezone("America/Toronto").departureTimezone()).isEqualTo("America/Toronto");
        assertThat(base.withConvertedPrices(null, null, "EUR", List.of()).acceptedMobileMoneyNetworks())
                .isEqualTo(networks);
        assertThat(base.withMobileMoneyNetworks(List.of()).acceptedMobileMoneyNetworks()).isEmpty();
    }
}
