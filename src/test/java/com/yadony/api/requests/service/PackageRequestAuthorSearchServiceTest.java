package com.yadony.api.requests.service;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.StorageService;
import com.yadony.api.requests.dto.PackageRequestAuthorSearchResponse;
import com.yadony.api.requests.dto.PackageRequestAuthorSearchResponse.OpenRequest;
import com.yadony.api.requests.entity.PackageRequestEntity;
import com.yadony.api.requests.repository.PackageRequestAuthorSearchReadModel;
import com.yadony.api.requests.repository.PackageRequestRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PackageRequestAuthorSearchService")
class PackageRequestAuthorSearchServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);

    @Mock PackageRequestAuthorSearchReadModel readModel;
    @Mock PackageRequestRepository packageRequestRepository;
    @Mock UserRepository userRepository;
    @Mock BlockVisibility blockVisibility;
    @Mock StorageService storageService;

    private PackageRequestAuthorSearchService service;
    private UUID viewerId;

    @BeforeEach
    void setUp() {
        service = new PackageRequestAuthorSearchService(readModel, packageRequestRepository, userRepository,
                blockVisibility, storageService);
        viewerId = UUID.randomUUID();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"n", " @n ", "@@", "   "})
    @DisplayName("moins de 2 caractères après nettoyage : liste vide, aucune lecture en base")
    void shortQuery_returnsEmptyWithoutAnyQuery(String q) {
        assertThat(service.search("uid", q).results()).isEmpty();
        verifyNoInteractions(readModel, packageRequestRepository, userRepository, blockVisibility, storageService);
    }

    @Test
    @DisplayName("saisie repliée, appelant et blocages partent vers la requête ; rien trouvé : pas d'autre lecture")
    void passesViewerAndBlocks() {
        UUID blocked = UUID.randomUUID();
        when(userRepository.findByFirebaseUid("uid")).thenReturn(Optional.of(user(viewerId, "Moi", null)));
        when(blockVisibility.hiddenUserIdsFor(viewerId)).thenReturn(Set.of(blocked));
        when(readModel.findAuthors(anyString(), any(), any(), anyInt())).thenReturn(List.of());

        assertThat(service.search("uid", " @NDÈYE ").results()).isEmpty();

        verify(readModel).findAuthors("ndeye", viewerId, Set.of(blocked), 8);
        verifyNoInteractions(packageRequestRepository);
    }

    @Test
    @DisplayName("appelant inconnu ou sans uid : recherche sans appelant")
    void unknownOrMissingViewer() {
        when(userRepository.findByFirebaseUid("ghost")).thenReturn(Optional.empty());
        when(blockVisibility.hiddenUserIdsFor(null)).thenReturn(Set.of());
        when(readModel.findAuthors(anyString(), any(), any(), anyInt())).thenReturn(List.of());

        service.search("ghost", "ndeye");
        service.search(null, "ndeye");

        verify(readModel, org.mockito.Mockito.times(2)).findAuthors("ndeye", null, Set.of(), 8);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("résultat : prénom et initiale, 5 demandes au plus par date (sans date en dernier), ordre de la requête")
    void buildsResults() {
        UUID ndeyeId = UUID.randomUUID();
        UUID awaId = UUID.randomUUID();
        UUID vanishedId = UUID.randomUUID();
        UUID noRequestId = UUID.randomUUID();
        UserEntity ndeye = user(ndeyeId, "Ndèye", "Fall");
        ndeye.setUsername("ndeye_f");
        ndeye.setAvatarUrl("avatars/ndeye.jpg");
        ndeye.setAverageRating(new BigDecimal("4.90"));
        ndeye.setRatingCount(3);
        ndeye.setKycStatus(KycStatus.VERIFIED);
        UserEntity awa = user(awaId, "Awa", null);
        awa.setUsername("awa");
        UserEntity noRequest = user(noRequestId, "Nd", "Sans");

        when(userRepository.findByFirebaseUid("uid")).thenReturn(Optional.of(user(viewerId, "Moi", null)));
        when(blockVisibility.hiddenUserIdsFor(viewerId)).thenReturn(Set.of());
        List<UUID> ids = List.of(ndeyeId, vanishedId, noRequestId, awaId);
        when(readModel.findAuthors(eq("nd"), eq(viewerId), any(), eq(8))).thenReturn(List.of(
                new PackageRequestAuthorSearchReadModel.Candidate(ndeyeId, 7),
                new PackageRequestAuthorSearchReadModel.Candidate(vanishedId, 1),
                new PackageRequestAuthorSearchReadModel.Candidate(noRequestId, 1),
                new PackageRequestAuthorSearchReadModel.Candidate(awaId, 1)));
        when(userRepository.findAllById(ids)).thenReturn(List.of(ndeye, awa, noRequest));
        List<PackageRequestEntity> requests = new ArrayList<>();
        PackageRequestEntity flexible = request(ndeyeId, null);
        requests.add(flexible);
        for (int i = 6; i >= 1; i--) {
            requests.add(request(ndeyeId, TODAY.plusDays(i)));
        }
        PackageRequestEntity awaRequest = request(awaId, TODAY.plusDays(3));
        requests.add(awaRequest);
        when(packageRequestRepository.findAll(any(Specification.class))).thenReturn(requests);
        when(storageService.avatarUrl(any())).thenAnswer(inv ->
                "avatars/ndeye.jpg".equals(inv.getArgument(0)) ? "https://cdn.example/ndeye.jpg" : null);

        List<PackageRequestAuthorSearchResponse.Result> results = service.search("uid", "Nd").results();

        assertThat(results).extracting(PackageRequestAuthorSearchResponse.Result::userId).containsExactly(ndeyeId, awaId);
        PackageRequestAuthorSearchResponse.Result n = results.get(0);
        assertThat(n.displayName()).isEqualTo("Ndèye F.");
        assertThat(n.username()).isEqualTo("ndeye_f");
        assertThat(n.avatarUrl()).isEqualTo("https://cdn.example/ndeye.jpg");
        assertThat(n.rating()).isEqualByComparingTo("4.90");
        assertThat(n.ratingCount()).isEqualTo(3);
        assertThat(n.kycVerified()).isTrue();
        assertThat(n.openRequestCount()).isEqualTo(7);
        assertThat(n.openRequests()).hasSize(PackageRequestAuthorSearchResponse.MAX_OPEN_REQUESTS)
                .extracting(OpenRequest::desiredDate)
                .containsExactly(TODAY.plusDays(1), TODAY.plusDays(2), TODAY.plusDays(3), TODAY.plusDays(4),
                        TODAY.plusDays(5));
        PackageRequestAuthorSearchResponse.Result a = results.get(1);
        assertThat(a.displayName()).isEqualTo("Awa");
        assertThat(a.kycVerified()).isFalse();
        assertThat(a.openRequests()).containsExactly(new OpenRequest(awaRequest.getId(), "Paris", "Dakar",
                TODAY.plusDays(3)));
    }

    @Test
    @DisplayName("ordre des demandes : date souhaitée, sans date en dernier, puis identifiant")
    void desiredDateOrder() {
        UUID sender = UUID.randomUUID();
        PackageRequestEntity flexible = request(sender, null);
        PackageRequestEntity later = request(sender, TODAY.plusDays(5));
        PackageRequestEntity sooner = request(sender, TODAY.plusDays(1));

        List<PackageRequestEntity> sorted = new ArrayList<>(List.of(flexible, later, sooner));
        sorted.sort(PackageRequestAuthorSearchService.BY_DESIRED_DATE);

        assertThat(sorted).containsExactly(sooner, later, flexible);
    }

    private static PackageRequestEntity request(UUID senderId, LocalDate desiredDate) {
        PackageRequestEntity r = new PackageRequestEntity();
        ReflectionTestUtils.setField(r, "id", UUID.randomUUID());
        r.setSenderId(senderId);
        r.setDepartureCity("Paris");
        r.setArrivalCity("Dakar");
        r.setDesiredDate(desiredDate);
        return r;
    }

    private static UserEntity user(UUID id, String firstName, String lastName) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setFirstName(firstName);
        u.setLastName(lastName);
        return u;
    }
}
