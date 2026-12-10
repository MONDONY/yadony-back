package com.yadony.api.ratings;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.ratings.dto.RatingRequestResponse;
import com.yadony.api.tracking.TrackingEventEntity;
import com.yadony.api.tracking.TrackingEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** File des avis à donner : filtres, tri, agrégats du trajet, photo de livraison (dépendances simulées). */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RatingRequestQueryServiceTest {

    @Mock UserRepository userRepository;
    @Mock RatingRequestRepository requestRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock BidRepository bidRepository;
    @Mock TrackingEventRepository trackingEventRepository;
    @Mock BlockVisibility blockVisibility;
    @Mock StorageService storageService;

    private final String uid = "uid-viewer";
    private final UUID viewerId = UUID.randomUUID();
    private final UUID announcementId = UUID.randomUUID();
    private RatingRequestQueryService service;

    @BeforeEach
    void setUp() {
        service = new RatingRequestQueryService(userRepository, requestRepository, announcementRepository,
                bidRepository, trackingEventRepository, blockVisibility, storageService);
        UserEntity viewer = user(viewerId, "Moi", "Moi", false);
        when(userRepository.findByFirebaseUid(uid)).thenReturn(Optional.of(viewer));
        when(blockVisibility.hiddenUserIdsFor(viewerId)).thenReturn(Set.of());
        AnnouncementEntity announcement = new AnnouncementEntity();
        announcement.setDepartureCity("Paris");
        announcement.setArrivalCity("Dakar");
        announcement.setDepartureDate(LocalDate.of(2026, 12, 1));
        ReflectionTestUtils.setField(announcement, "id", announcementId);
        when(announcementRepository.findAllById(anyCollection())).thenReturn(List.of(announcement));
    }

    private UserEntity user(UUID id, String first, String last, boolean verified) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setFirstName(first);
        u.setLastName(last);
        u.setUsername("user" + id.toString().substring(0, 8));
        u.setAvatarUrl("https://cdn/avatar-" + first + ".jpg");
        u.setKycStatus(verified ? KycStatus.VERIFIED : KycStatus.NOT_STARTED);
        return u;
    }

    private RatingRequestEntity request(UUID otherId, LocalDateTime lastDeliveredAt, RatingRequestStatus status,
                                        UUID... bidIds) {
        RatingRequestEntity r = new RatingRequestEntity();
        ReflectionTestUtils.setField(r, "id", UUID.randomUUID());
        r.setRaterId(viewerId);
        r.setRatedUserId(otherId);
        r.setAnnouncementId(announcementId);
        r.setRaterRole(RatingRaterRole.SENDER);
        r.setStatus(status);
        r.setFirstDeliveredAt(lastDeliveredAt);
        r.setLastDeliveredAt(lastDeliveredAt);
        r.setExpiresAt(lastDeliveredAt.plusDays(14));
        r.setBidIds(Set.of(bidIds));
        return r;
    }

    private BidEntity bid(UUID id, String kg) {
        BidEntity b = new BidEntity();
        ReflectionTestUtils.setField(b, "id", id);
        b.setWeightKg(new BigDecimal(kg));
        return b;
    }

    private TrackingEventEntity photo(UUID bidId, String key) {
        TrackingEventEntity e = new TrackingEventEntity();
        e.setBidId(bidId);
        e.setPhotoUrl(key);
        return e;
    }

    private LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private void givenRequests(RatingRequestEntity... requests) {
        when(requestRepository.findPendingForRater(eq(viewerId), any())).thenReturn(List.of(requests));
        for (RatingRequestEntity r : requests) {
            r.getBidIds().forEach(id -> when(bidRepository.findAllById(anyCollection()))
                    .thenAnswer(inv -> ((java.util.Collection<UUID>) inv.getArgument(0)).stream()
                            .map(x -> bid(x, "3.00")).toList()));
        }
    }

    @Test
    @DisplayName("tri du plus ancien au plus récent, sans demande faite ni échue")
    void list_orderedOldestFirst_excludesDoneAndExpired() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID(), d = UUID.randomUUID();
        UserEntity ua = user(a, "Awa", "Diop", true), ub = user(b, "Bob", "Martin", false),
                uc = user(c, "Cécile", "Faye", false), ud = user(d, "Dame", "Ba", false);
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(ua, ub, uc, ud));
        RatingRequestEntity recent = request(a, now().minusDays(1), RatingRequestStatus.PENDING, UUID.randomUUID());
        RatingRequestEntity oldest = request(b, now().minusDays(10), RatingRequestStatus.PENDING, UUID.randomUUID());
        RatingRequestEntity done = request(c, now().minusDays(5), RatingRequestStatus.DONE, UUID.randomUUID());
        RatingRequestEntity expired = request(d, now().minusDays(20), RatingRequestStatus.PENDING, UUID.randomUUID());
        givenRequests(recent, done, oldest, expired);

        List<RatingRequestResponse> result = service.listForUser(uid);

        assertThat(result).extracting(r -> r.otherParty().id()).containsExactly(b, a);
        assertThat(result.get(0).raterRole()).isEqualTo("SENDER");
        assertThat(result.get(0).otherParty().displayName()).isEqualTo("Bob M.");
        assertThat(result.get(0).otherParty().identityVerified()).isFalse();
        assertThat(result.get(1).otherParty().identityVerified()).isTrue();
        assertThat(result.get(0).otherParty().avatarUrl()).isEqualTo("https://cdn/avatar-Bob.jpg");
        assertThat(result.get(0).trip().departureCity()).isEqualTo("Paris");
        assertThat(result.get(0).trip().arrivalCity()).isEqualTo("Dakar");
        assertThat(result.get(0).trip().departureDate()).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(result.get(0).expiresAt()).isEqualTo(oldest.getExpiresAt());
    }

    @Test
    @DisplayName("demande dont tous les colis ont disparu : absente de la file")
    void list_dropsRequestWithoutAnyLiveBid() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        UUID liveBid = UUID.randomUUID(), goneBid = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection()))
                .thenReturn(List.of(user(a, "Awa", "Diop", true), user(b, "Bob", "Martin", false)));
        RatingRequestEntity alive = request(a, now().minusDays(1), RatingRequestStatus.PENDING, liveBid);
        RatingRequestEntity orphan = request(b, now().minusDays(2), RatingRequestStatus.PENDING, goneBid);
        when(requestRepository.findPendingForRater(eq(viewerId), any())).thenReturn(List.of(alive, orphan));
        when(bidRepository.findAllById(anyCollection())).thenReturn(List.of(bid(liveBid, "3.00")));

        List<RatingRequestResponse> result = service.listForUser(uid);

        assertThat(result).extracting(r -> r.otherParty().id()).containsExactly(a);
    }

    @Test
    @DisplayName("toutes les demandes sans colis vivant : file vide, sans lire les photos")
    void list_emptyWhenNoRequestHasALiveBid() {
        UUID other = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(user(other, "Awa", "Diop", false)));
        when(requestRepository.findPendingForRater(eq(viewerId), any())).thenReturn(List.of(
                request(other, now().minusDays(1), RatingRequestStatus.PENDING, UUID.randomUUID())));
        when(bidRepository.findAllById(anyCollection())).thenReturn(List.of());

        assertThat(service.listForUser(uid)).isEmpty();
        verify(trackingEventRepository, never()).findLivePhotosByBidIdsAndType(anyCollection(), any());
    }

    @Test
    @DisplayName("nombre de colis et poids total sommés sur les colis de la demande")
    void list_aggregatesParcelCountAndWeight() {
        UUID other = UUID.randomUUID(), bid1 = UUID.randomUUID(), bid2 = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(user(other, "Awa", "Diop", false)));
        RatingRequestEntity r = request(other, now().minusDays(1), RatingRequestStatus.PENDING, bid1, bid2);
        when(requestRepository.findPendingForRater(eq(viewerId), any())).thenReturn(List.of(r));
        when(bidRepository.findAllById(anyCollection())).thenReturn(List.of(bid(bid1, "3.00"), bid(bid2, "5.00")));

        List<RatingRequestResponse> result = service.listForUser(uid);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).parcelCount()).isEqualTo(2);
        assertThat(result.get(0).totalWeightKg()).isEqualByComparingTo("8");
        assertThat(result.get(0).bidIds()).containsExactlyInAnyOrder(bid1, bid2);
    }

    @Test
    @DisplayName("photo de livraison signée une heure quand elle existe")
    void list_photoSignedWhenPresent() {
        UUID other = UUID.randomUUID(), bid1 = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(user(other, "Awa", "Diop", false)));
        givenRequests(request(other, now().minusDays(1), RatingRequestStatus.PENDING, bid1));
        when(trackingEventRepository.findLivePhotosByBidIdsAndType(anyCollection(), any()))
                .thenReturn(List.of(photo(bid1, "tracking/x/1_arrivee.jpg")));
        when(storageService.generatePresignedUrl("tracking/x/1_arrivee.jpg", Duration.ofHours(1)))
                .thenReturn("https://signed/photo");

        assertThat(service.listForUser(uid).get(0).photoUrl()).isEqualTo("https://signed/photo");
    }

    @Test
    @DisplayName("photo nulle quand elle est purgée (aucune photo vivante)")
    void list_photoNullWhenPurged() {
        UUID other = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(user(other, "Awa", "Diop", false)));
        givenRequests(request(other, now().minusDays(1), RatingRequestStatus.PENDING, UUID.randomUUID()));
        when(trackingEventRepository.findLivePhotosByBidIdsAndType(anyCollection(), any()))
                .thenReturn(List.of());

        assertThat(service.listForUser(uid).get(0).photoUrl()).isNull();
        verify(storageService, never()).generatePresignedUrl(anyString(), any());
    }

    @Test
    @DisplayName("stockage en panne : la demande reste listée, sans photo")
    void list_photoNullWhenSigningFails() {
        UUID other = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(user(other, "Awa", "Diop", false)));
        UUID bid1 = UUID.randomUUID();
        givenRequests(request(other, now().minusDays(1), RatingRequestStatus.PENDING, bid1));
        when(trackingEventRepository.findLivePhotosByBidIdsAndType(anyCollection(), any()))
                .thenReturn(List.of(photo(bid1, "tracking/x/1_arrivee.jpg")));
        when(storageService.generatePresignedUrl(anyString(), any())).thenThrow(new IllegalStateException("R2 down"));

        List<RatingRequestResponse> result = service.listForUser(uid);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).photoUrl()).isNull();
    }

    @Test
    @DisplayName("autre partie supprimée : la demande n'est pas listée")
    void list_excludesDeletedOtherParty() {
        UUID alive = UUID.randomUUID(), gone = UUID.randomUUID();
        // L'utilisateur supprimé n'est pas renvoyé par le repository (@Where deleted_at IS NULL).
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(user(alive, "Awa", "Diop", false)));
        givenRequests(
                request(alive, now().minusDays(2), RatingRequestStatus.PENDING, UUID.randomUUID()),
                request(gone, now().minusDays(3), RatingRequestStatus.PENDING, UUID.randomUUID()));

        assertThat(service.listForUser(uid)).extracting(r -> r.otherParty().id()).containsExactly(alive);
    }

    @Test
    @DisplayName("autre partie marquée supprimée mais chargée : exclue aussi")
    void list_excludesSoftDeletedLoadedParty() {
        UUID gone = UUID.randomUUID();
        UserEntity deleted = user(gone, "Awa", "Diop", false);
        deleted.softDelete();
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(deleted));
        givenRequests(request(gone, now().minusDays(2), RatingRequestStatus.PENDING, UUID.randomUUID()));

        assertThat(service.listForUser(uid)).isEmpty();
    }

    @Test
    @DisplayName("autre partie bloquée ou bloquante : la demande n'est pas listée")
    void list_excludesBlockedParty() {
        UUID blocked = UUID.randomUUID(), ok = UUID.randomUUID();
        when(blockVisibility.hiddenUserIdsFor(viewerId)).thenReturn(Set.of(blocked));
        when(userRepository.findAllById(anyCollection()))
                .thenReturn(List.of(user(blocked, "Bob", "Martin", false), user(ok, "Awa", "Diop", false)));
        givenRequests(
                request(blocked, now().minusDays(2), RatingRequestStatus.PENDING, UUID.randomUUID()),
                request(ok, now().minusDays(1), RatingRequestStatus.PENDING, UUID.randomUUID()));

        assertThat(service.listForUser(uid)).extracting(r -> r.otherParty().id()).containsExactly(ok);
    }

    @Test
    @DisplayName("aucune demande : liste vide, sans autre lecture")
    void list_empty() {
        when(requestRepository.findPendingForRater(eq(viewerId), any())).thenReturn(List.of());

        assertThat(service.listForUser(uid)).isEmpty();
        verify(userRepository, never()).findAllById(anyCollection());
    }

    @Test
    @DisplayName("jeton sans compte : 401")
    void list_unknownUser_401() {
        when(userRepository.findByFirebaseUid("inconnu")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.listForUser("inconnu"))
                .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    @DisplayName("trajet introuvable : la demande n'est pas listée")
    void list_skipsRequestWithoutAnnouncement() {
        UUID other = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(user(other, "Awa", "Diop", false)));
        givenRequests(request(other, now().minusDays(1), RatingRequestStatus.PENDING, UUID.randomUUID()));
        when(announcementRepository.findAllById(anyCollection())).thenReturn(List.of());

        assertThat(service.listForUser(uid)).isEmpty();
    }

    @Test
    @DisplayName("file de 1 puis 3 demandes : mêmes appels de repository (pas de N+1)")
    void list_repositoryCallsConstantWhenQueueGrows() {
        UUID o1 = UUID.randomUUID(), o2 = UUID.randomUUID(), o3 = UUID.randomUUID();
        UUID b1 = UUID.randomUUID(), b2 = UUID.randomUUID(), b3 = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(
                user(o1, "Awa", "Diop", false), user(o2, "Bob", "Martin", false), user(o3, "Cécile", "Faye", false)));
        when(bidRepository.findAllById(anyCollection()))
                .thenReturn(List.of(bid(b1, "1.00"), bid(b2, "2.00"), bid(b3, "3.00")));
        when(trackingEventRepository.findLivePhotosByBidIdsAndType(anyCollection(), any()))
                .thenReturn(List.of(photo(b1, "k1"), photo(b2, "k2"), photo(b3, "k3")));
        when(storageService.generatePresignedUrl(anyString(), any())).thenReturn("https://signed");
        RatingRequestEntity r1 = request(o1, now().minusDays(3), RatingRequestStatus.PENDING, b1);
        RatingRequestEntity r2 = request(o2, now().minusDays(2), RatingRequestStatus.PENDING, b2);
        RatingRequestEntity r3 = request(o3, now().minusDays(1), RatingRequestStatus.PENDING, b3);

        when(requestRepository.findPendingForRater(eq(viewerId), any())).thenReturn(List.of(r1));
        assertThat(service.listForUser(uid)).hasSize(1);
        when(requestRepository.findPendingForRater(eq(viewerId), any())).thenReturn(List.of(r1, r2, r3));
        assertThat(service.listForUser(uid)).hasSize(3);

        // Deux appels de service (1 puis 3 demandes) : exactement une lecture par repository et par appel.
        verify(bidRepository, times(2)).findAllById(anyCollection());
        verify(trackingEventRepository, times(2)).findLivePhotosByBidIdsAndType(anyCollection(), any());
        verify(userRepository, times(2)).findAllById(anyCollection());
        verify(announcementRepository, times(2)).findAllById(anyCollection());
        verify(blockVisibility, times(2)).hiddenUserIdsFor(viewerId);
    }

    @Test
    @DisplayName("la photo d'une demande vient d'un de ses colis, pas de ceux des autres demandes")
    void list_photoComesFromOwnBids() {
        UUID o1 = UUID.randomUUID(), o2 = UUID.randomUUID(), b1 = UUID.randomUUID(), b2 = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection()))
                .thenReturn(List.of(user(o1, "Awa", "Diop", false), user(o2, "Bob", "Martin", false)));
        when(bidRepository.findAllById(anyCollection())).thenReturn(List.of(bid(b1, "1.00"), bid(b2, "2.00")));
        when(trackingEventRepository.findLivePhotosByBidIdsAndType(anyCollection(), any()))
                .thenReturn(List.of(photo(b2, "k2")));
        when(storageService.generatePresignedUrl(eq("k2"), any())).thenReturn("https://signed/k2");
        when(requestRepository.findPendingForRater(eq(viewerId), any())).thenReturn(List.of(
                request(o1, now().minusDays(2), RatingRequestStatus.PENDING, b1),
                request(o2, now().minusDays(1), RatingRequestStatus.PENDING, b2)));

        List<RatingRequestResponse> result = service.listForUser(uid);

        assertThat(result.get(0).photoUrl()).isNull();
        assertThat(result.get(1).photoUrl()).isEqualTo("https://signed/k2");
    }

    @Test
    @DisplayName("colis supprimé : absent de bidIds, parcelCount == bidIds.size()")
    void list_bidIdsOnlyLoadedBids() {
        UUID other = UUID.randomUUID(), alive = UUID.randomUUID(), deleted = UUID.randomUUID();
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(user(other, "Awa", "Diop", false)));
        when(requestRepository.findPendingForRater(eq(viewerId), any())).thenReturn(List.of(
                request(other, now().minusDays(1), RatingRequestStatus.PENDING, alive, deleted)));
        // Le colis supprimé n'est pas renvoyé par le repository (@Where deleted_at IS NULL).
        when(bidRepository.findAllById(anyCollection())).thenReturn(List.of(bid(alive, "4.00")));

        RatingRequestResponse response = service.listForUser(uid).get(0);

        assertThat(response.bidIds()).containsExactly(alive);
        assertThat(response.parcelCount()).isEqualTo(response.bidIds().size()).isEqualTo(1);
        assertThat(response.totalWeightKg()).isEqualByComparingTo("4");
    }
}
