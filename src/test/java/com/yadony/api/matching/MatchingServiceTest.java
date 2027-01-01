package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.matching.dto.MatchingRequestDto;
import com.yadony.api.requests.entity.PackageRequestEntity;
import com.yadony.api.requests.entity.PackageRequestStatus;
import com.yadony.api.requests.repository.PackageRequestRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MatchingServiceTest {

    @Mock private AnnouncementRepository announcementRepository;
    @Mock private PackageRequestRepository packageRequestRepository;
    @Mock private UserRepository userRepository;
    @Mock private com.yadony.api.payments.currency.ExchangeRateService exchangeRateService;
    @Mock private com.yadony.api.common.BlockVisibility blockVisibility;
    @Mock private com.yadony.api.config.PlatformSettingsService platformSettingsService;

    @InjectMocks private MatchingService matchingService;

    private static final UUID TRAVELER_ID = UUID.randomUUID();
    private static final UUID SENDER_ID = UUID.randomUUID();
    private static final UUID ANNOUNCEMENT_ID = UUID.randomUUID();
    private static final UUID REQUEST_ID = UUID.randomUUID();

    private AnnouncementEntity activeAnnouncement;
    private UserEntity sender;

    @BeforeEach
    void setup() throws Exception {
        activeAnnouncement = new AnnouncementEntity();
        setField(activeAnnouncement, "id", ANNOUNCEMENT_ID);
        activeAnnouncement.setTravelerId(TRAVELER_ID);
        activeAnnouncement.setDepartureCity("Paris");
        activeAnnouncement.setArrivalCity("Dakar");
        activeAnnouncement.setDepartureDate(LocalDate.now().plusDays(10));
        activeAnnouncement.setAvailableKg(BigDecimal.valueOf(20));
        activeAnnouncement.setPricePerKg(BigDecimal.valueOf(5));
        activeAnnouncement.setStatus(AnnouncementStatus.ACTIVE);

        sender = new UserEntity();
        setField(sender, "id", SENDER_ID);
        sender.setFirstName("Marie");
        sender.setLastName("Dupont");
        setField(sender, "averageRating", BigDecimal.valueOf(4.5));
        setField(sender, "totalShipments", 8);
    }

    /** PROD-1R : un trajet dont le dépôt est clos ne sert plus de base aux suggestions. */
    @Nested
    @DisplayName("trajets au dépôt clos")
    class HandoverDeadlineFilter {

        @Test
        void findMatchingRequests_ignoreUnTrajetDontLaDateLimiteEstPassee() {
            activeAnnouncement.setHandoverDeadline(
                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));

            assertThat(matchingService.findMatchingRequests(TRAVELER_ID)).isEmpty();
            verifyNoInteractions(packageRequestRepository);
        }

        @Test
        void findBestMatchByRequestId_ignoreUnTrajetDontLaDateLimiteEstPassee() {
            activeAnnouncement.setHandoverDeadline(
                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));

            assertThat(matchingService.findBestMatchByRequestId(TRAVELER_ID)).isEmpty();
            verifyNoInteractions(packageRequestRepository);
        }

        @Test
        void openForDeposit_garde_lesTrajetsSansLimiteOuALimiteAVenirEnUtc() {
            AnnouncementEntity noDeadline = new AnnouncementEntity();
            AnnouncementEntity inOneHour = new AnnouncementEntity();
            inOneHour.setTimezone("Europe/Paris");
            inOneHour.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(1));
            AnnouncementEntity passed = new AnnouncementEntity();
            passed.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(5));

            assertThat(MatchingService.openForDeposit(List.of(noDeadline, inOneHour, passed)))
                    .containsExactly(noDeadline, inOneHour);
        }

        @Test
        void openForDeposit_ecarteLesTrajetsCaches() {
            AnnouncementEntity shown = new AnnouncementEntity();
            AnnouncementEntity hidden = new AnnouncementEntity();
            hidden.setHidden(true);

            assertThat(MatchingService.openForDeposit(List.of(shown, hidden))).containsExactly(shown);
        }
    }

    @Nested
    @DisplayName("masquage des expéditeurs bloqués")
    class BlockVisibilityFilter {

        /** Une demande d'un expéditeur bloqué ne doit pas remonter dans les
         *  suggestions du voyageur, même si le corridor correspond parfaitement. */
        @Test
        void findMatchingRequests_ecarteLesDemandesDUnExpediteurMasque() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(blockVisibility.hiddenUserIdsFor(TRAVELER_ID)).thenReturn(Set.of(SENDER_ID));

            assertThat(matchingService.findMatchingRequests(TRAVELER_ID)).isEmpty();
            // L'expéditeur masqué n'est même pas chargé.
            verify(userRepository, never()).findById(SENDER_ID);
        }

        @Test
        void findBestMatchByRequestId_ecarteLesDemandesDUnExpediteurMasque() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(blockVisibility.hiddenUserIdsFor(TRAVELER_ID)).thenReturn(Set.of(SENDER_ID));

            assertThat(matchingService.findBestMatchByRequestId(TRAVELER_ID)).isEmpty();
        }

        @Test
        void findBestMatchByRequestId_conserveLesAutresExpediteurs() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(blockVisibility.hiddenUserIdsFor(TRAVELER_ID))
                    .thenReturn(Set.of(UUID.randomUUID()));
            when(userRepository.findAllById(Set.of(SENDER_ID))).thenReturn(List.of(sender));

            assertThat(matchingService.findBestMatchByRequestId(TRAVELER_ID))
                    .containsKey(REQUEST_ID);
        }
    }

    @Nested
    @DisplayName("findMatchingRequests")
    class FindMatchingRequests {

        @Test
        void returnsMatchingRequest_whenCorridorAndDateAndWeightMatch() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            assertThat(results).hasSize(1);
            MatchingRequestDto dto = results.get(0);
            assertThat(dto.tripId()).isEqualTo(ANNOUNCEMENT_ID.toString());
            assertThat(dto.tripCorridor()).isEqualTo("Paris → Dakar");
            assertThat(dto.senderId()).isEqualTo(SENDER_ID.toString());
            // Nom de famille abrégé : ce DTO part vers un voyageur, pas vers le back-office.
            assertThat(dto.senderName()).isEqualTo("Marie D.");
            assertThat(dto.senderInitials()).isEqualTo("MD");
            assertThat(dto.senderRating()).isEqualTo(4.5);
            assertThat(dto.weightKg()).isEqualTo(5.0);
        }

        @Test
        void findMatchingRequests_excludesRequestOfOtherMode() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(TransportMode.BOAT);
            activeAnnouncement.setTransportMode(TransportMode.PLANE);
            when(platformSettingsService.transportBoatEnabled()).thenReturn(true);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));

            assertThat(matchingService.findMatchingRequests(TRAVELER_ID)).isEmpty();
        }

        @Test
        void findMatchingRequests_includesAnyModeRequest() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(null);
            activeAnnouncement.setTransportMode(TransportMode.BOAT);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            assertThat(matchingService.findMatchingRequests(TRAVELER_ID)).hasSize(1);
        }

        @Test
        void toDto_carriesTripAndRequestModes() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(null);
            activeAnnouncement.setTransportMode(TransportMode.CAR);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            MatchingRequestDto dto = matchingService.findMatchingRequests(TRAVELER_ID).get(0);

            assertThat(dto.tripTransportMode()).isEqualTo("CAR");
            assertThat(dto.requestTransportMode()).isNull();
        }

        @Test
        void findMatchingRequests_includesRoadRequestOnInterchangeableRoadMode() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(TransportMode.CAR);
            activeAnnouncement.setTransportMode(TransportMode.BUS);
            when(platformSettingsService.transportRoadEnabled()).thenReturn(true);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);
            assertThat(results).hasSize(1);
            // Le trajet garde son propre mode (BUS), la demande le sien (CAR) : dony-pro affiche les deux.
            assertThat(results.get(0).tripTransportMode()).isEqualTo("BUS");
            assertThat(results.get(0).requestTransportMode()).isEqualTo("CAR");
        }

        @Test
        void planeRequest_matchesBusTrip_whenAllSwitchesOff() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(TransportMode.PLANE);
            activeAnnouncement.setTransportMode(TransportMode.BUS);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            assertThat(matchingService.findMatchingRequests(TRAVELER_ID)).hasSize(1);
        }

        @Test
        void planeRequest_excludesBusTrip_whenRoadOn() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(TransportMode.PLANE);
            activeAnnouncement.setTransportMode(TransportMode.BUS);
            when(platformSettingsService.transportRoadEnabled()).thenReturn(true);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));

            assertThat(matchingService.findMatchingRequests(TRAVELER_ID)).isEmpty();
        }

        @Test
        void findBestMatchByRequestId_ignoresMode_whenAllSwitchesOff() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(TransportMode.PLANE);
            activeAnnouncement.setTransportMode(TransportMode.BUS);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));

            assertThat(matchingService.findBestMatchByRequestId(TRAVELER_ID)).containsKey(REQUEST_ID);
        }

        @Test
        void findBestMatchByRequestId_excludesRequestOfOtherMode() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(TransportMode.BOAT);
            activeAnnouncement.setTransportMode(TransportMode.PLANE);
            when(platformSettingsService.transportBoatEnabled()).thenReturn(true);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));

            assertThat(matchingService.findBestMatchByRequestId(TRAVELER_ID)).isEmpty();
        }

        /**
         * Budget en XOF face à un prix en EUR : sans conversion, 5000 F CFA/kg
         * « couvrait » 5 EUR/kg (5000 >= 5 → 35/35). Le score doit comparer sur le
         * pivot EUR : 5000 F ≈ 7,62 EUR/kg ≥ 5 EUR/kg — mais l'inverse (budget
         * 3 EUR/kg face à 5000 F/kg) doit échouer au lieu de scorer 5/35 à tort.
         */
        @Test
        void matchScore_convertsBudgetAndPrice_whenCurrenciesDiffer() throws Exception {
            // Demande XOF : budget 6000 F pour 3 kg → 2000 F/kg ≈ 3,05 EUR/kg.
            PackageRequestEntity request = buildRequest(3, LocalDate.now().plusDays(10), 3);
            request.setCurrency("XOF");
            request.setTargetPriceEur(BigDecimal.valueOf(6000));
            // Annonce EUR à 5 EUR/kg, pivot posé (V235).
            activeAnnouncement.setCurrency("EUR");
            activeAnnouncement.setPricePerKgEur(new BigDecimal("5.0000"));

            when(exchangeRateService.toEurPivot(
                    org.mockito.ArgumentMatchers.argThat(v -> v != null && v.doubleValue() == 2000.0),
                    org.mockito.ArgumentMatchers.eq("XOF")))
                    .thenReturn(new BigDecimal("3.0490"));
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            // weight 3/20 → ratio 0,15 → 34 ; budget 3,05 < 5×0,8 → 5 ; date → 25.
            // Sans conversion, 2000 >= 5 aurait donné 35 (score 94).
            assertThat(results.get(0).matchScore()).isEqualTo(64);
        }

        @Test
        void flexibleDateRequest_matchesAnyTripDate_withFlexibleDateScore() throws Exception {
            PackageRequestEntity dated = buildRequest(5, activeAnnouncement.getDepartureDate(), 3);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(dated));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            int exactScore = matchingService.findMatchingRequests(TRAVELER_ID).get(0).matchScore();

            // « Date flexible » : aucune date, la demande colle à tous les trajets du corridor.
            PackageRequestEntity flexible = buildRequest(5, null, 0);
            flexible.setDateToleranceDays(null);
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(flexible));

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            assertThat(results).hasSize(1);
            assertThat(results.get(0).matchScore())
                    .isEqualTo(exactScore - 25 + MatchingService.FLEXIBLE_DATE_SCORE);
        }

        @Test
        void excludesRequest_whenWeightExceedsAvailableKg() throws Exception {
            PackageRequestEntity request = buildRequest(25, LocalDate.now().plusDays(10), 3);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            assertThat(results).isEmpty();
        }

        @Test
        void excludesRequest_whenDateOutsideTolerance() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(20), 3);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            assertThat(results).isEmpty();
        }

        @Test
        void returnsEmpty_whenNoActiveAnnouncements() {
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of());

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            assertThat(results).isEmpty();
        }

        @Test
        void excludesRequest_whenSenderNotFound() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            assertThat(results).isEmpty();
        }

        @Test
        void sortsByMatchScoreDesc() throws Exception {
            PackageRequestEntity lowBudget = buildRequest(5, LocalDate.now().plusDays(10), 3);
            setField(lowBudget, "targetPriceEur", BigDecimal.valueOf(1)); // low budget → low score

            PackageRequestEntity goodBudget = buildRequest(5, LocalDate.now().plusDays(10), 3);
            setField(goodBudget, "targetPriceEur", BigDecimal.valueOf(100)); // good budget → high score

            UUID goodId = UUID.randomUUID();
            setField(goodBudget, "id", goodId);

            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor(anyString(), anyString()))
                    .thenReturn(List.of(lowBudget, goodBudget));
            when(userRepository.findById(any())).thenReturn(Optional.of(sender));

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            assertThat(results).hasSize(2);
            assertThat(results.get(0).matchScore()).isGreaterThanOrEqualTo(results.get(1).matchScore());
        }

        @Test
        void handlesNullSenderFields_gracefully() throws Exception {
            UserEntity senderNoName = new UserEntity();
            setField(senderNoName, "id", SENDER_ID);
            setField(senderNoName, "username", "user1785153600");
            setField(senderNoName, "totalShipments", 0);

            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(senderNoName));

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            assertThat(results).hasSize(1);
            // Expéditeur sans prénom : c'est le username qui le nomme, plus son rôle.
            assertThat(results.get(0).senderName()).isEqualTo("user1785153600");
            assertThat(results.get(0).senderRating()).isEqualTo(0.0);
        }
    }

    @Nested
    @DisplayName("findTravelersMatchingPackage")
    class FindTravelersMatchingPackage {

        @Test
        void returnsTravelerId_whenCorridorWeightDateMatch() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepository.findActiveByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(activeAnnouncement));

            List<UUID> travelers = matchingService.findTravelersMatchingPackage(REQUEST_ID);

            assertThat(travelers).containsExactly(TRAVELER_ID);
        }

        @Test
        void excludesTrip_whenModeDiffersAndASwitchIsOn() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(TransportMode.PLANE);
            activeAnnouncement.setTransportMode(TransportMode.BUS);
            when(platformSettingsService.transportRoadEnabled()).thenReturn(true);
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepository.findActiveByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(activeAnnouncement));

            assertThat(matchingService.findTravelersMatchingPackage(REQUEST_ID)).isEmpty();
        }

        @Test
        void ignoresMode_whenAllSwitchesOff() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setTransportMode(TransportMode.PLANE);
            activeAnnouncement.setTransportMode(TransportMode.BUS);
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepository.findActiveByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(activeAnnouncement));

            assertThat(matchingService.findTravelersMatchingPackage(REQUEST_ID)).containsExactly(TRAVELER_ID);
        }

        @Test
        void flexibleDateRequest_notifiesTravelerWhateverTheTripDate() throws Exception {
            PackageRequestEntity request = buildRequest(5, null, 0);
            request.setDateToleranceDays(null);
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepository.findActiveByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(activeAnnouncement));

            assertThat(matchingService.findTravelersMatchingPackage(REQUEST_ID)).containsExactly(TRAVELER_ID);
        }

        @Test
        void returnsEmpty_whenRequestNotFound() {
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.empty());

            assertThat(matchingService.findTravelersMatchingPackage(REQUEST_ID)).isEmpty();
        }

        @Test
        void returnsEmpty_whenRequestNotOpen() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            setField(request, "status", PackageRequestStatus.NEGOTIATING);
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThat(matchingService.findTravelersMatchingPackage(REQUEST_ID)).isEmpty();
        }

        @Test
        void excludesTrip_whenWeightExceedsAvailableKg() throws Exception {
            PackageRequestEntity request = buildRequest(25, LocalDate.now().plusDays(10), 3);
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepository.findActiveByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(activeAnnouncement));

            assertThat(matchingService.findTravelersMatchingPackage(REQUEST_ID)).isEmpty();
        }

        @Test
        void excludesTrip_whenDateOutsideTolerance() throws Exception {
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(30), 3);
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepository.findActiveByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(activeAnnouncement));

            assertThat(matchingService.findTravelersMatchingPackage(REQUEST_ID)).isEmpty();
        }

        @Test
        void deduplicatesTraveler_whenMultipleTripsMatch() throws Exception {
            AnnouncementEntity secondTrip = new AnnouncementEntity();
            setField(secondTrip, "id", UUID.randomUUID());
            secondTrip.setTravelerId(TRAVELER_ID); // même voyageur, 2e trajet
            secondTrip.setDepartureCity("Paris");
            secondTrip.setArrivalCity("Dakar");
            secondTrip.setDepartureDate(LocalDate.now().plusDays(11));
            secondTrip.setAvailableKg(BigDecimal.valueOf(20));
            secondTrip.setPricePerKg(BigDecimal.valueOf(5));
            secondTrip.setStatus(AnnouncementStatus.FULL);

            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepository.findActiveByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(activeAnnouncement, secondTrip));

            assertThat(matchingService.findTravelersMatchingPackage(REQUEST_ID))
                    .containsExactly(TRAVELER_ID);
        }
    }

    @Nested
    @DisplayName("findBestMatchByRequestId")
    class FindBestMatchByRequestId {

        @Test
        void findBestMatchByRequestId_dedupliqueUneDemandeCompatibleAvecDeuxTrajets() throws Exception {
            UUID travelerId = UUID.randomUUID();
            UUID requestId = UUID.randomUUID();

            // Deux trajets du même voyageur sur le même corridor, à des dates proches.
            AnnouncementEntity trajetFaible = new AnnouncementEntity();
            setField(trajetFaible, "id", UUID.randomUUID());
            trajetFaible.setTravelerId(travelerId);
            trajetFaible.setDepartureCity("Paris");
            trajetFaible.setArrivalCity("Dakar");
            trajetFaible.setDepartureDate(LocalDate.of(2026, 8, 20));
            trajetFaible.setAvailableKg(new BigDecimal("8"));
            trajetFaible.setPricePerKg(new BigDecimal("20"));

            AnnouncementEntity trajetFort = new AnnouncementEntity();
            setField(trajetFort, "id", UUID.randomUUID());
            trajetFort.setTravelerId(travelerId);
            trajetFort.setDepartureCity("Paris");
            trajetFort.setArrivalCity("Dakar");
            trajetFort.setDepartureDate(LocalDate.of(2026, 8, 10));
            trajetFort.setAvailableKg(new BigDecimal("30"));
            trajetFort.setPricePerKg(new BigDecimal("5"));

            PackageRequestEntity demande = new PackageRequestEntity();
            setField(demande, "id", requestId);
            demande.setSenderId(UUID.randomUUID());
            demande.setStatus(PackageRequestStatus.OPEN);
            demande.setDepartureCity("Paris");
            demande.setArrivalCity("Dakar");
            demande.setDesiredDate(LocalDate.of(2026, 8, 10));
            demande.setDateToleranceDays((short) 15);
            demande.setWeightKg(new BigDecimal("2"));
            demande.setTargetPriceEur(new BigDecimal("40"));
            setField(demande, "createdAt", LocalDateTime.of(2026, 7, 1, 10, 0));

            UserEntity expediteur = new UserEntity();
            setField(expediteur, "id", demande.getSenderId());

            when(announcementRepository.findActiveByTravelerId(travelerId))
                    .thenReturn(List.of(trajetFaible, trajetFort));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(demande));
            when(userRepository.findAllById(any())).thenReturn(List.of(expediteur));

            Map<UUID, MatchingService.MatchInfo> result = matchingService.findBestMatchByRequestId(travelerId);

            assertThat(result).hasSize(1);
            MatchingService.MatchInfo info = result.get(requestId);
            assertThat(info.tripId()).isEqualTo(trajetFort.getId());
            assertThat(info.tripDepartureDate()).isEqualTo(LocalDate.of(2026, 8, 10));
            assertThat(info.matchScore()).isGreaterThan(0);

            // Les expéditeurs sont chargés en un seul appel, jamais un findById par
            // candidat : cette méthode est rappelée à chaque page de recherche.
            verify(userRepository, times(1)).findAllById(any());
            verify(userRepository, never()).findById(any());
        }

        @Test
        void findBestMatchByRequestId_ordonneParScoreDecroissant() throws Exception {
            UUID travelerId = UUID.randomUUID();

            AnnouncementEntity trajet = new AnnouncementEntity();
            setField(trajet, "id", UUID.randomUUID());
            trajet.setTravelerId(travelerId);
            trajet.setDepartureCity("Paris");
            trajet.setArrivalCity("Dakar");
            trajet.setDepartureDate(LocalDate.of(2026, 8, 10));
            trajet.setAvailableKg(new BigDecimal("30"));
            trajet.setPricePerKg(new BigDecimal("10"));

            // Budget généreux + colis léger + date exacte → score élevé.
            PackageRequestEntity forte = new PackageRequestEntity();
            setField(forte, "id", UUID.randomUUID());
            forte.setSenderId(UUID.randomUUID());
            forte.setStatus(PackageRequestStatus.OPEN);
            forte.setDepartureCity("Paris");
            forte.setArrivalCity("Dakar");
            forte.setDesiredDate(LocalDate.of(2026, 8, 10));
            forte.setDateToleranceDays((short) 5);
            forte.setWeightKg(new BigDecimal("1"));
            forte.setTargetPriceEur(new BigDecimal("50"));
            setField(forte, "createdAt", LocalDateTime.of(2026, 7, 1, 10, 0));

            // Budget serré + colis lourd → score bas.
            PackageRequestEntity faible = new PackageRequestEntity();
            setField(faible, "id", UUID.randomUUID());
            faible.setSenderId(UUID.randomUUID());
            faible.setStatus(PackageRequestStatus.OPEN);
            faible.setDepartureCity("Paris");
            faible.setArrivalCity("Dakar");
            faible.setDesiredDate(LocalDate.of(2026, 8, 10));
            faible.setDateToleranceDays((short) 5);
            faible.setWeightKg(new BigDecimal("28"));
            faible.setTargetPriceEur(new BigDecimal("30"));
            setField(faible, "createdAt", LocalDateTime.of(2026, 7, 1, 10, 0));

            UserEntity u1 = new UserEntity();
            setField(u1, "id", forte.getSenderId());
            UserEntity u2 = new UserEntity();
            setField(u2, "id", faible.getSenderId());

            when(announcementRepository.findActiveByTravelerId(travelerId)).thenReturn(List.of(trajet));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(faible, forte));
            when(userRepository.findAllById(any())).thenReturn(List.of(u1, u2));

            Map<UUID, MatchingService.MatchInfo> result = matchingService.findBestMatchByRequestId(travelerId);

            assertThat(result.keySet()).containsExactly(forte.getId(), faible.getId());
        }

        @Test
        void findBestMatchByRequestId_aucunTrajetActif_retourneMapVide() {
            UUID travelerId = UUID.randomUUID();
            when(announcementRepository.findActiveByTravelerId(travelerId)).thenReturn(List.of());

            assertThat(matchingService.findBestMatchByRequestId(travelerId)).isEmpty();
        }

        @Test
        void findBestMatchByRequestId_trajetsActifsMaisAucuneDemandeCompatible_retourneMapVide()
                throws Exception {
            // Le voyageur a bien un trajet actif, mais la seule demande du corridor
            // pèse plus que la capacité disponible → aucun match.
            UUID travelerId = UUID.randomUUID();

            AnnouncementEntity trajet = new AnnouncementEntity();
            setField(trajet, "id", UUID.randomUUID());
            trajet.setTravelerId(travelerId);
            trajet.setDepartureCity("Paris");
            trajet.setArrivalCity("Dakar");
            trajet.setDepartureDate(LocalDate.of(2026, 8, 10));
            trajet.setAvailableKg(new BigDecimal("5"));
            trajet.setPricePerKg(new BigDecimal("10"));

            PackageRequestEntity tropLourde = new PackageRequestEntity();
            setField(tropLourde, "id", UUID.randomUUID());
            tropLourde.setSenderId(UUID.randomUUID());
            tropLourde.setStatus(PackageRequestStatus.OPEN);
            tropLourde.setDepartureCity("Paris");
            tropLourde.setArrivalCity("Dakar");
            tropLourde.setDesiredDate(LocalDate.of(2026, 8, 10));
            tropLourde.setDateToleranceDays((short) 5);
            tropLourde.setWeightKg(new BigDecimal("30"));
            tropLourde.setTargetPriceEur(new BigDecimal("50"));

            when(announcementRepository.findActiveByTravelerId(travelerId)).thenReturn(List.of(trajet));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(tropLourde));

            assertThat(matchingService.findBestMatchByRequestId(travelerId)).isEmpty();
            // Aucun candidat retenu → aucun chargement d'expéditeur.
            verify(userRepository, never()).findAllById(any());
        }

        @Test
        void findBestMatchByRequestId_expediteurIntrouvable_exclutLaDemande() throws Exception {
            UUID travelerId = UUID.randomUUID();

            AnnouncementEntity trajet = new AnnouncementEntity();
            setField(trajet, "id", UUID.randomUUID());
            trajet.setTravelerId(travelerId);
            trajet.setDepartureCity("Paris");
            trajet.setArrivalCity("Dakar");
            trajet.setDepartureDate(LocalDate.of(2026, 8, 10));
            trajet.setAvailableKg(new BigDecimal("30"));
            trajet.setPricePerKg(new BigDecimal("10"));

            PackageRequestEntity orpheline = new PackageRequestEntity();
            setField(orpheline, "id", UUID.randomUUID());
            orpheline.setSenderId(UUID.randomUUID());
            orpheline.setStatus(PackageRequestStatus.OPEN);
            orpheline.setDepartureCity("Paris");
            orpheline.setArrivalCity("Dakar");
            orpheline.setDesiredDate(LocalDate.of(2026, 8, 10));
            orpheline.setDateToleranceDays((short) 5);
            orpheline.setWeightKg(new BigDecimal("2"));
            orpheline.setTargetPriceEur(new BigDecimal("50"));

            when(announcementRepository.findActiveByTravelerId(travelerId)).thenReturn(List.of(trajet));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(orpheline));
            // Le chargement groupé ne ramène pas l'expéditeur → demande exclue,
            // sémantique identique à l'ancien findById().isEmpty().
            when(userRepository.findAllById(any())).thenReturn(List.of());

            assertThat(matchingService.findBestMatchByRequestId(travelerId)).isEmpty();
        }

        @Test
        void findBestMatchByRequestId_conserveLesDemandesEnNegociation() throws Exception {
            // Le repository dédié renvoie OPEN + NEGOTIATING ; le service ne doit pas
            // re-filtrer sur le statut, sinon un voyageur qui négocie perdrait la
            // demande de sa propre liste filtrée.
            UUID travelerId = UUID.randomUUID();

            AnnouncementEntity trajet = new AnnouncementEntity();
            setField(trajet, "id", UUID.randomUUID());
            trajet.setTravelerId(travelerId);
            trajet.setDepartureCity("Paris");
            trajet.setArrivalCity("Dakar");
            trajet.setDepartureDate(LocalDate.of(2026, 8, 10));
            trajet.setAvailableKg(new BigDecimal("30"));
            trajet.setPricePerKg(new BigDecimal("10"));

            PackageRequestEntity enNegociation = new PackageRequestEntity();
            setField(enNegociation, "id", UUID.randomUUID());
            enNegociation.setSenderId(UUID.randomUUID());
            enNegociation.setStatus(PackageRequestStatus.NEGOTIATING);
            enNegociation.setDepartureCity("Paris");
            enNegociation.setArrivalCity("Dakar");
            enNegociation.setDesiredDate(LocalDate.of(2026, 8, 10));
            enNegociation.setDateToleranceDays((short) 5);
            enNegociation.setWeightKg(new BigDecimal("2"));
            enNegociation.setTargetPriceEur(new BigDecimal("50"));

            UserEntity expediteur = new UserEntity();
            setField(expediteur, "id", enNegociation.getSenderId());

            when(announcementRepository.findActiveByTravelerId(travelerId)).thenReturn(List.of(trajet));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(enNegociation));
            when(userRepository.findAllById(any())).thenReturn(List.of(expediteur));

            assertThat(matchingService.findBestMatchByRequestId(travelerId))
                    .containsOnlyKeys(enNegociation.getId());
        }
    }

    /**
     * Lot 2 route (B5) : kilo libre, taille et poids max par colis. Les interrupteurs route et bateau
     * sont éteints (mocks à false) : le mode est ignoré, seules les nouvelles règles jouent.
     */
    @Nested
    @DisplayName("taille, poids max par colis et kilo libre")
    class SizeAndParcelWeight {

        private AnnouncementEntity roadTrip(CapacityUnit unit, String availableKg,
                                            String maxParcelKg, ItemSize maxSize) {
            activeAnnouncement.setTransportMode(TransportMode.CAR);
            activeAnnouncement.setCapacityUnit(unit);
            activeAnnouncement.setAvailableKg(new BigDecimal(availableKg));
            activeAnnouncement.setMaxParcelWeightKg(maxParcelKg == null ? null : new BigDecimal(maxParcelKg));
            activeAnnouncement.setMaxItemSize(maxSize);
            return activeAnnouncement;
        }

        private boolean suggested(PackageRequestEntity request) {
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            lenient().when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            return !matchingService.findMatchingRequests(TRAVELER_ID).isEmpty();
        }

        private boolean notified(PackageRequestEntity request) {
            when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepository.findActiveByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(activeAnnouncement));
            return !matchingService.findTravelersMatchingPackage(REQUEST_ID).isEmpty();
        }

        private boolean bestMatched(PackageRequestEntity request) {
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenOrNegotiatingByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(request));
            lenient().when(userRepository.findAllById(any())).thenReturn(List.of(sender));
            return matchingService.findBestMatchByRequestId(TRAVELER_ID).containsKey(request.getId());
        }

        @Test
        void kgFreeRoadTrip_matches25kgRequest() throws Exception {
            roadTrip(CapacityUnit.KG_FREE, "1", null, null);
            PackageRequestEntity request = buildRequest(25, LocalDate.now().plusDays(10), 3);

            assertThat(suggested(request)).isTrue();
        }

        @Test
        void kgFreeRoadTrip_matches25kgRequest_onNotificationPath() throws Exception {
            roadTrip(CapacityUnit.KG_FREE, "1", null, null);

            assertThat(notified(buildRequest(25, LocalDate.now().plusDays(10), 3))).isTrue();
        }

        @Test
        void kgFreeRoadTrip_matches25kgRequest_onBestMatchPath() throws Exception {
            roadTrip(CapacityUnit.KG_FREE, "1", null, null);

            assertThat(bestMatched(buildRequest(25, LocalDate.now().plusDays(10), 3))).isTrue();
        }

        @Test
        void kgFreeRoadTrip_maxParcelWeight20_doesNotMatch25kg() throws Exception {
            roadTrip(CapacityUnit.KG_FREE, "1", "20", null);

            assertThat(suggested(buildRequest(25, LocalDate.now().plusDays(10), 3))).isFalse();
        }

        @Test
        void kgFreeRoadTrip_maxParcelWeight20_doesNotMatch25kg_onNotificationPath() throws Exception {
            roadTrip(CapacityUnit.KG_FREE, "1", "20", null);

            assertThat(notified(buildRequest(25, LocalDate.now().plusDays(10), 3))).isFalse();
        }

        @Test
        void kgFreeRoadTrip_maxParcelWeight20_doesNotMatch25kg_onBestMatchPath() throws Exception {
            roadTrip(CapacityUnit.KG_FREE, "1", "20", null);

            assertThat(bestMatched(buildRequest(25, LocalDate.now().plusDays(10), 3))).isFalse();
        }

        @Test
        void kgFreeRoadTrip_maxParcelWeight20_matches20kgRequest() throws Exception {
            roadTrip(CapacityUnit.KG_FREE, "1", "20", null);

            assertThat(suggested(buildRequest(20, LocalDate.now().plusDays(10), 3))).isTrue();
        }

        @Test
        void kgFreeRoadTrip_scoreWeightPartIsNeutral() throws Exception {
            // La capacité technique (~1 kg) n'est pas une vraie capacité : la part « poids » du score
            // est neutre (20 sur 40), elle ne tombe pas à 0 ni ne dépend de la valeur technique.
            roadTrip(CapacityUnit.KG_FREE, "1", null, null);
            when(announcementRepository.findActiveByTravelerId(TRAVELER_ID))
                    .thenReturn(List.of(activeAnnouncement));
            when(packageRequestRepository.findOpenByCorridor("Paris", "Dakar"))
                    .thenReturn(List.of(buildRequest(25, LocalDate.now().plusDays(10), 3)));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            List<MatchingRequestDto> results = matchingService.findMatchingRequests(TRAVELER_ID);

            // 20 (poids neutre) + 5 (budget 1,2 €/kg, sous 80 % du prix 5 €/kg) + 25 (date exacte).
            assertThat(results).hasSize(1);
            assertThat(results.get(0).matchScore()).isEqualTo(20 + 5 + 25);
        }

        private void asBoatPerM3Trip() {
            activeAnnouncement.setTransportMode(TransportMode.BOAT);
            activeAnnouncement.setCapacityUnit(CapacityUnit.KG_EXACT);
            activeAnnouncement.setAvailableKg(null);
            activeAnnouncement.setPricePerKg(null);
            activeAnnouncement.setPricePerM3(new BigDecimal("600"));
            activeAnnouncement.setVolumeCapacityM3(new BigDecimal("2"));
            activeAnnouncement.setAvailableVolumeM3(new BigDecimal("2"));
        }

        private PackageRequestEntity withVolume(PackageRequestEntity request, String volumeM3) {
            request.setVolumeM3(volumeM3 == null ? null : new BigDecimal(volumeM3));
            return request;
        }

        @Test
        void boatPerM3Trip_requestVolumeFits_matchesAllThreePaths() throws Exception {
            // Réservation au volume (BB2) : un trajet au m³ est proposé au voyageur (suggestion), à
            // l'expéditeur et en notification dès que le volume de la demande tient dans le restant (2 m³).
            // Aucun NPE : ni kilos ni prix au kilo à lire.
            asBoatPerM3Trip();

            assertThat(suggested(withVolume(buildRequest(25, LocalDate.now().plusDays(10), 3), "0.096"))).isTrue();
            assertThat(notified(withVolume(buildRequest(25, LocalDate.now().plusDays(10), 3), "2.000"))).isTrue();
            assertThat(bestMatched(withVolume(buildRequest(15, LocalDate.now().plusDays(10), 3), "1.5"))).isTrue();
        }

        @Test
        void boatPerM3Trip_requestVolumeTooLarge_isExcludedFromAllThreePaths() throws Exception {
            asBoatPerM3Trip();

            assertThat(suggested(withVolume(buildRequest(25, LocalDate.now().plusDays(10), 3), "2.001"))).isFalse();
            assertThat(notified(withVolume(buildRequest(25, LocalDate.now().plusDays(10), 3), "2.001"))).isFalse();
            assertThat(bestMatched(withVolume(buildRequest(15, LocalDate.now().plusDays(10), 3), "3"))).isFalse();
        }

        @Test
        void boatPerM3Trip_requestWithoutVolume_isExcluded() throws Exception {
            // Sans dimensions, ni prix ni place au m³ : la liaison serait refusée (boat-dimensions-required).
            asBoatPerM3Trip();

            assertThat(suggested(buildRequest(25, LocalDate.now().plusDays(10), 3))).isFalse();
            assertThat(notified(buildRequest(25, LocalDate.now().plusDays(10), 3))).isFalse();
            assertThat(bestMatched(buildRequest(15, LocalDate.now().plusDays(10), 3))).isFalse();
        }

        @Test
        void boatPerKgTrip_stillMatches() throws Exception {
            // Un bateau au kilo (volume facultatif) se réserve comme avant : il reste proposé, et son volume
            // facultatif ne filtre rien (même une demande plus volumineuse passe, seuls les kilos comptent).
            activeAnnouncement.setTransportMode(TransportMode.BOAT);
            activeAnnouncement.setCapacityUnit(CapacityUnit.KG_EXACT);
            activeAnnouncement.setAvailableKg(new BigDecimal("30"));
            activeAnnouncement.setVolumeCapacityM3(new BigDecimal("2"));
            activeAnnouncement.setAvailableVolumeM3(new BigDecimal("2"));

            assertThat(notified(buildRequest(25, LocalDate.now().plusDays(10), 3))).isTrue();
            assertThat(notified(withVolume(buildRequest(25, LocalDate.now().plusDays(10), 3), "5"))).isTrue();
        }

        @Test
        void exactRoadTrip_1500kg_matches1200kgRequest() throws Exception {
            // Garde-fou (déjà vert avant B5) : la route compte en tonnes, 1 200 kg tiennent dans 1 500 kg.
            roadTrip(CapacityUnit.KG_EXACT, "1500", null, null);

            assertThat(suggested(buildRequest(1200, LocalDate.now().plusDays(10), 3))).isTrue();
        }

        @Test
        void exactRoadTrip_1500kg_doesNotMatch1600kgRequest() throws Exception {
            roadTrip(CapacityUnit.KG_EXACT, "1500", null, null);

            assertThat(suggested(buildRequest(1600, LocalDate.now().plusDays(10), 3))).isFalse();
        }

        @Test
        void exactRoadTrip_maxParcelWeightAppliesBelowAvailableKg() throws Exception {
            roadTrip(CapacityUnit.KG_EXACT, "500", "20", null);

            assertThat(suggested(buildRequest(25, LocalDate.now().plusDays(10), 3))).isFalse();
        }

        @Test
        void sizeL_request_doesNotMatch_tripMaxM() throws Exception {
            roadTrip(CapacityUnit.KG_EXACT, "500", null, ItemSize.M);
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setItemSize(ItemSize.L);

            assertThat(suggested(request)).isFalse();
        }

        @Test
        void sizeL_request_doesNotMatch_tripMaxM_onNotificationAndBestMatchPaths() throws Exception {
            roadTrip(CapacityUnit.KG_EXACT, "500", null, ItemSize.M);
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setItemSize(ItemSize.L);

            assertThat(notified(request)).isFalse();
            assertThat(bestMatched(request)).isFalse();
        }

        @Test
        void sizeM_request_matches_tripMaxL() throws Exception {
            roadTrip(CapacityUnit.KG_EXACT, "500", null, ItemSize.L);
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setItemSize(ItemSize.M);

            assertThat(suggested(request)).isTrue();
        }

        @Test
        void requestWithoutSize_matchesSizedTrip() throws Exception {
            roadTrip(CapacityUnit.KG_EXACT, "500", null, ItemSize.S);
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);

            assertThat(request.getItemSize()).isNull();
            assertThat(suggested(request)).isTrue();
        }

        @Test
        void tripWithoutSize_matchesSizedRequest() throws Exception {
            roadTrip(CapacityUnit.KG_EXACT, "500", null, null);
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setItemSize(ItemSize.XL);

            assertThat(suggested(request)).isTrue();
        }

        @Test
        void exactKgTrip_unchanged() throws Exception {
            // Garde-fou (déjà vert avant B5) : avion, 10 kg restants, aucune limite ni taille.
            activeAnnouncement.setAvailableKg(new BigDecimal("10"));

            assertThat(suggested(buildRequest(12, LocalDate.now().plusDays(10), 3))).isFalse();
            assertThat(notified(buildRequest(12, LocalDate.now().plusDays(10), 3))).isFalse();
            assertThat(suggested(buildRequest(10, LocalDate.now().plusDays(10), 3))).isTrue();
        }

        @Test
        void planeTripWithoutLimits_ignoresRequestSize() throws Exception {
            // Un trajet avion existant n'a ni taille max ni poids max : la taille d'une demande ne le filtre pas.
            PackageRequestEntity request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setItemSize(ItemSize.XL);

            assertThat(suggested(request)).isTrue();
        }
    }

    /** Demande Paris → Thiès, trajet Paris → Dakar : une ville identique, l'autre dans le même pays. */
    @Nested
    @DisplayName("findNearbyTravelers")
    class FindNearbyTravelers {

        private PackageRequestEntity request;

        @BeforeEach
        void nearbyRequest() throws Exception {
            request = buildRequest(5, LocalDate.now().plusDays(10), 3);
            request.setArrivalCity("Thiès");
            activeAnnouncement.setDepartureCountryCode("FR");
            activeAnnouncement.setArrivalCountryCode("SN");
            lenient().when(packageRequestRepository.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            lenient().when(announcementRepository.findCountryCodeByCityName("Paris")).thenReturn(Optional.of("FR"));
            lenient().when(announcementRepository.findCountryCodeByCityName("Thiès")).thenReturn(Optional.of("SN"));
            trips(activeAnnouncement);
        }

        private void trips(AnnouncementEntity... trips) {
            lenient().when(announcementRepository.findActiveByCountries("FR", "SN", LocalDate.now()))
                    .thenReturn(List.of(trips));
        }

        private List<UUID> nearby() {
            return matchingService.findNearbyTravelers(REQUEST_ID);
        }

        @Test
        void tripToAnotherCityOfTheCountry_isFound() {
            assertThat(nearby()).containsExactly(TRAVELER_ID);
        }

        @Test
        void bothCitiesDiffer_isNotFound() {
            activeAnnouncement.setDepartureCity("Lyon");

            assertThat(nearby()).isEmpty();
        }

        @Test
        void requestNoLongerOpen_isEmpty() {
            request.setStatus(PackageRequestStatus.CANCELLED);

            assertThat(nearby()).isEmpty();
        }

        @Test
        void unknownCity_neverQueriesTrips() {
            request.setArrivalCity("Villeinconnue");

            assertThat(nearby()).isEmpty();
            verify(announcementRepository, never()).findActiveByCountries(any(), any(), any());
        }

        /** Il reçoit déjà la notification « deux villes identiques ». */
        @Test
        void travelerWhoAlsoHasTheExactTrip_isExcluded() {
            AnnouncementEntity exact = new AnnouncementEntity();
            exact.setTravelerId(TRAVELER_ID);
            exact.setDepartureCity("Paris");
            exact.setArrivalCity("Thiès");
            exact.setDepartureDate(LocalDate.now().plusDays(10));
            exact.setAvailableKg(BigDecimal.valueOf(20));
            when(announcementRepository.findActiveByCorridor("Paris", "Thiès")).thenReturn(List.of(exact));

            assertThat(nearby()).isEmpty();
        }

        @Test
        void senderOwnTrip_isExcluded() {
            activeAnnouncement.setTravelerId(SENDER_ID);

            assertThat(nearby()).isEmpty();
        }

        /** L'offre serait refusée (announcement/currency-mismatch). */
        @Test
        void otherCurrency_isExcluded() {
            activeAnnouncement.setCurrency("XOF");

            assertThat(nearby()).isEmpty();
        }

        @Test
        void hiddenTrip_isExcluded() {
            activeAnnouncement.setHidden(true);

            assertThat(nearby()).isEmpty();
        }

        @Test
        void handoverDeadlinePassed_isExcluded() {
            activeAnnouncement.setHandoverDeadline(
                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));

            assertThat(nearby()).isEmpty();
        }

        @Test
        void parcelTooHeavy_isExcluded() {
            activeAnnouncement.setAvailableKg(BigDecimal.valueOf(4));

            assertThat(nearby()).isEmpty();
        }

        @Test
        void outsideTheDateWindow_isExcluded() {
            activeAnnouncement.setDepartureDate(LocalDate.now().plusDays(14));

            assertThat(nearby()).isEmpty();
        }

        @Test
        void twoNearbyTripsOfOneTraveler_giveOneLine() {
            trips(activeAnnouncement, activeAnnouncement);

            assertThat(nearby()).containsExactly(TRAVELER_ID);
        }
    }

    // ---- Helpers ----

    private PackageRequestEntity buildRequest(int weightKg, LocalDate desiredDate, int toleranceDays)
            throws Exception {
        PackageRequestEntity req = new PackageRequestEntity();
        setField(req, "id", REQUEST_ID);
        req.setSenderId(SENDER_ID);
        req.setDepartureCity("Paris");
        req.setArrivalCity("Dakar");
        req.setDesiredDate(desiredDate);
        req.setDateToleranceDays((short) toleranceDays);
        req.setWeightKg(BigDecimal.valueOf(weightKg));
        req.setContentCategory("Vêtements");
        req.setDescription("Colis de vêtements pour la famille");
        req.setTargetPriceEur(BigDecimal.valueOf(30));
        req.setStatus(PackageRequestStatus.OPEN);
        setField(req, "createdAt", LocalDateTime.now().minusDays(1));
        return req;
    }

    private void setField(Object target, String fieldName, Object value) throws Exception {
        Class<?> clazz = target.getClass();
        while (clazz != null) {
            try {
                var field = clazz.getDeclaredField(fieldName);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new NoSuchFieldException("Field " + fieldName + " not found on " + target.getClass());
    }
}
