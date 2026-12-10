package com.yadony.api.matching;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.dto.TravelerSearchResponse;
import com.yadony.api.matching.dto.TravelerSearchResponse.NextRoute;
import com.yadony.api.matching.dto.TravelerSearchResponse.OpenTrip;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("TravelerSearchService")
class TravelerSearchServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 10, 23, 30);

    @Mock TravelerSearchReadModel readModel;
    @Mock AnnouncementRepository announcementRepository;
    @Mock UserRepository userRepository;
    @Mock BlockVisibility blockVisibility;
    @Mock StorageService storageService;

    private TravelerSearchService service;
    private UUID viewerId;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-10T23:30:00Z"), ZoneOffset.UTC);
        service = new TravelerSearchService(readModel, announcementRepository, userRepository, blockVisibility,
                storageService, clock);
        viewerId = UUID.randomUUID();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"k", " k ", "@k", " @ k", "@@", "   "})
    @DisplayName("moins de 2 caractères après nettoyage : liste vide, aucune lecture en base")
    void shortQuery_returnsEmptyWithoutAnyQuery(String q) {
        TravelerSearchResponse response = service.search("uid", q);

        assertThat(response.results()).isEmpty();
        verifyNoInteractions(readModel, announcementRepository, userRepository, blockVisibility, storageService);
    }

    @Test
    @DisplayName("saisie repliée, appelant, blocages, date et heure du jour partent vers la requête ; 8 au plus")
    void passesViewerBlocksAndClock() {
        UUID blocked = UUID.randomUUID();
        when(userRepository.findByFirebaseUid("uid")).thenReturn(Optional.of(user(viewerId, "Moi", null)));
        when(blockVisibility.hiddenUserIdsFor(viewerId)).thenReturn(Set.of(blocked));
        when(readModel.findTravelers(anyString(), any(), any(), any(), any(), anyInt())).thenReturn(List.of());

        TravelerSearchResponse response = service.search("uid", " @Kôro ");

        assertThat(response.results()).isEmpty();
        verify(readModel).findTravelers("koro", viewerId, Set.of(blocked), TODAY, NOW, 8);
        verifyNoInteractions(announcementRepository);
    }

    @Test
    @DisplayName("appelant inconnu en base, ou sans uid : recherche sans appelant")
    void unknownOrMissingViewer() {
        when(userRepository.findByFirebaseUid("ghost")).thenReturn(Optional.empty());
        when(blockVisibility.hiddenUserIdsFor(null)).thenReturn(Set.of());
        when(readModel.findTravelers(anyString(), any(), any(), any(), any(), anyInt())).thenReturn(List.of());

        service.search("ghost", "koro");
        service.search(null, "koro");

        verify(userRepository).findByFirebaseUid("ghost");
        verify(readModel, org.mockito.Mockito.times(2)).findTravelers("koro", null, Set.of(), TODAY, NOW, 8);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("résultat : prénom et initiale, champs de carte, 5 trajets ouverts au plus, ordre de la requête")
    void buildsResultsInQueryOrder() {
        UUID koroId = UUID.randomUUID();
        UUID koraId = UUID.randomUUID();
        UUID vanishedId = UUID.randomUUID();
        UUID noTripId = UUID.randomUUID();
        UserEntity koro = user(koroId, "Koro", "Diallo");
        koro.setUsername("koro_d");
        koro.setAvatarUrl("avatars/koro.jpg");
        koro.setAverageRating(new BigDecimal("4.50"));
        koro.setRatingCount(7);
        koro.setKycStatus(KycStatus.VERIFIED);
        UserEntity kora = user(koraId, "Kora", null);
        kora.setUsername("kora_pro");
        kora.setGpPro(true);
        kora.setKycStatus(KycStatus.PENDING);
        UserEntity noTrip = user(noTripId, "Korane", "Sans");

        when(userRepository.findByFirebaseUid("uid")).thenReturn(Optional.of(user(viewerId, "Moi", null)));
        when(blockVisibility.hiddenUserIdsFor(viewerId)).thenReturn(Set.of());
        List<UUID> ids = List.of(koraId, vanishedId, noTripId, koroId);
        when(readModel.findTravelers(eq("kor"), eq(viewerId), any(), eq(TODAY), eq(NOW), eq(8))).thenReturn(List.of(
                new TravelerSearchReadModel.Candidate(koraId, 1),
                new TravelerSearchReadModel.Candidate(vanishedId, 1),
                new TravelerSearchReadModel.Candidate(noTripId, 1),
                new TravelerSearchReadModel.Candidate(koroId, 6)));
        when(userRepository.findAllById(ids)).thenReturn(List.of(koro, kora, noTrip));
        List<AnnouncementEntity> trips = new ArrayList<>();
        trips.add(trip(koraId, "Lyon", "Abidjan", 2));
        for (int i = 1; i <= 6; i++) {
            trips.add(trip(koroId, "Paris", "Dakar", i));
        }
        when(announcementRepository.findAll(any(Specification.class), any(Sort.class))).thenReturn(trips);
        when(storageService.avatarUrl(any())).thenAnswer(inv ->
                "avatars/koro.jpg".equals(inv.getArgument(0)) ? "https://cdn.example/koro.jpg" : null);

        List<TravelerSearchResponse.Result> results = service.search("uid", "Kor").results();

        // Disparu entre les deux lectures, ou sans trajet retenu par la Specification : écarté. L'ordre reste.
        assertThat(results).extracting(TravelerSearchResponse.Result::travelerId).containsExactly(koraId, koroId);
        TravelerSearchResponse.Result gp = results.get(0);
        assertThat(gp.displayName()).isEqualTo("Kora");
        assertThat(gp.gpPro()).isTrue();
        assertThat(gp.kycVerified()).isFalse();
        assertThat(gp.openTripCount()).isEqualTo(1);
        assertThat(gp.avatarUrl()).isNull();
        assertThat(gp.nextRoute()).isEqualTo(new NextRoute("Lyon", "Abidjan", TODAY.plusDays(2)));
        TravelerSearchResponse.Result k = results.get(1);
        assertThat(k.displayName()).isEqualTo("Koro D.");
        assertThat(k.username()).isEqualTo("koro_d");
        assertThat(k.avatarUrl()).isEqualTo("https://cdn.example/koro.jpg");
        assertThat(k.rating()).isEqualByComparingTo("4.50");
        assertThat(k.ratingCount()).isEqualTo(7);
        assertThat(k.openTripCount()).isEqualTo(6);
        assertThat(k.kycVerified()).isTrue();
        assertThat(k.gpPro()).isFalse();
        assertThat(k.nextRoute()).isEqualTo(new NextRoute("Paris", "Dakar", TODAY.plusDays(1)));
        assertThat(k.openTrips()).hasSize(TravelerSearchResponse.MAX_OPEN_TRIPS)
                .extracting(OpenTrip::departureDate)
                .containsExactly(TODAY.plusDays(1), TODAY.plusDays(2), TODAY.plusDays(3), TODAY.plusDays(4),
                        TODAY.plusDays(5));
        assertThat(k.openTrips().get(0).id()).isEqualTo(trips.get(1).getId());
        verify(readModel, never()).findTravelers(eq("kor"), eq(null), any(), any(), any(), anyInt());
    }

    private static AnnouncementEntity trip(UUID travelerId, String from, String to, int inDays) {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", UUID.randomUUID());
        a.setTravelerId(travelerId);
        a.setDepartureCity(from);
        a.setArrivalCity(to);
        a.setDepartureDate(TODAY.plusDays(inDays));
        return a;
    }

    private static UserEntity user(UUID id, String firstName, String lastName) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setFirstName(firstName);
        u.setLastName(lastName);
        return u;
    }
}
