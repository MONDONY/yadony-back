package com.yadony.api.vitrine;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.media.MediaPurpose;
import com.yadony.api.vitrine.dto.VitrineResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VitrineServiceTest {

    private static final String UID = "uid-vitrine";

    @Mock UserRepository users;
    @Mock VitrinePosterRepository posters;
    @Mock StorageService storage;
    @Mock AuditService audit;
    @Mock TransactionTemplate tx;

    private VitrineService service;
    private UserEntity user;
    private UUID userId;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        service = new VitrineService(users, posters, storage, audit, tx);
        userId = UUID.randomUUID();
        user = new UserEntity() {
            @Override public UUID getId() { return userId; }
        };
        user.setFirebaseUid(UID);
        user.setGpPro(true);
        lenient().when(users.findByFirebaseUid(UID)).thenReturn(Optional.of(user));
        lenient().when(users.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
        lenient().when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0))
                .doInTransaction(null));
        lenient().when(storage.avatarUrl(anyString())).thenAnswer(inv -> "https://r2.test/" + inv.getArgument(0));
        lenient().when(posters.save(any(VitrinePosterEntity.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private static VitrinePosterEntity poster(VitrinePosterStatus status, String key, LocalDateTime reviewedAt) {
        VitrinePosterEntity p = new VitrinePosterEntity();
        p.setStatus(status);
        p.setStorageKey(key);
        p.setFocalY(new BigDecimal("0.250"));
        p.setReviewedAt(reviewedAt);
        return p;
    }

    private void stubPosters(VitrinePosterEntity live, VitrinePosterEntity pending, VitrinePosterEntity rejected) {
        lenient().when(posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.APPROVED))
                .thenReturn(Optional.ofNullable(live));
        lenient().when(posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.PENDING))
                .thenReturn(Optional.ofNullable(pending));
        lenient().when(posters.findFirstByUserIdAndStatusOrderByReviewedAtDesc(userId, VitrinePosterStatus.REJECTED))
                .thenReturn(Optional.ofNullable(rejected));
    }

    private static MockMultipartFile image(int size) {
        return new MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[size]);
    }

    // ---- lecture ----

    @Test
    void view_refusesAnAccountThatIsNotGpPro() {
        user.setGpPro(false);
        assertThatThrownBy(() -> service.view(UID)).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(e.getErrorCode()).isEqualTo("vitrine-gp-pro-only");
        });
    }

    @Test
    void view_unknownUserIs404() {
        when(users.findByFirebaseUid("other")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.view("other")).isInstanceOfSatisfying(YadonyBusinessException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void view_emptyVitrine() {
        stubPosters(null, null, null);
        assertThat(service.view(UID)).isEqualTo(new VitrineResponse(null, null, null, null));
    }

    @Test
    void view_showsTaglineLiveAndPending_andHidesTheRefusalWhileAPosterIsPending() {
        user.setTagline("Paris Dakar chaque semaine");
        LocalDateTime t = LocalDateTime.of(2026, 12, 1, 10, 0);
        VitrinePosterEntity pending = poster(VitrinePosterStatus.PENDING, "posters/u/new.jpg", null);
        stubPosters(poster(VitrinePosterStatus.APPROVED, "posters/u/live.jpg", t), pending,
                poster(VitrinePosterStatus.REJECTED, "posters/u/bad.jpg", t.plusDays(1)));

        VitrineResponse r = service.view(UID);

        assertThat(r.tagline()).isEqualTo("Paris Dakar chaque semaine");
        assertThat(r.livePoster()).isEqualTo(new VitrineResponse.LivePoster("https://r2.test/posters/u/live.jpg", 0.25));
        assertThat(r.pendingPoster().url()).isEqualTo("https://r2.test/posters/u/new.jpg");
        assertThat(r.pendingPoster().focalY()).isEqualTo(0.25);
        assertThat(r.rejectedPoster()).isNull();
    }

    @Test
    void view_showsARefusalNewerThanTheLivePoster() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 1, 10, 0);
        VitrinePosterEntity rejected = poster(VitrinePosterStatus.REJECTED, "posters/u/bad.jpg", t.plusDays(1));
        rejected.setRejectReason(VitrinePosterRejectReason.PHONE_NUMBER);
        stubPosters(poster(VitrinePosterStatus.APPROVED, "posters/u/live.jpg", t), null, rejected);

        assertThat(service.view(UID).rejectedPoster()).isEqualTo(
                new VitrineResponse.RejectedPoster(VitrinePosterRejectReason.PHONE_NUMBER, t.plusDays(1)));
    }

    @Test
    void view_showsARefusalWithoutLivePoster() {
        VitrinePosterEntity rejected = poster(VitrinePosterStatus.REJECTED, "k", LocalDateTime.now());
        rejected.setRejectReason(VitrinePosterRejectReason.BLURRY);
        stubPosters(null, null, rejected);

        assertThat(service.view(UID).rejectedPoster().reason()).isEqualTo(VitrinePosterRejectReason.BLURRY);
    }

    @Test
    void view_hidesARefusalOlderThanTheLivePoster() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 1, 10, 0);
        stubPosters(poster(VitrinePosterStatus.APPROVED, "posters/u/live.jpg", t), null,
                poster(VitrinePosterStatus.REJECTED, "posters/u/bad.jpg", t.minusDays(1)));

        assertThat(service.view(UID).rejectedPoster()).isNull();
    }

    // ---- envoi d'une affiche ----

    @Test
    void submit_replacesThePendingPoster_andDeletesItsFileAfterwards() {
        VitrinePosterEntity old = poster(VitrinePosterStatus.PENDING, "posters/" + userId + "/old.jpg", null);
        when(posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.PENDING))
                .thenReturn(Optional.of(old));
        when(storage.storeImage(any(), any())).thenReturn("posters/" + userId + "/new.jpg");

        service.submitPoster(UID, image(1000), 0.3);

        ArgumentCaptor<StorageService.MediaUpload> upload = ArgumentCaptor.forClass(StorageService.MediaUpload.class);
        verify(storage).storeImage(any(), upload.capture());
        assertThat(upload.getValue().prefix()).isEqualTo("posters/" + userId + "/");
        assertThat(upload.getValue().ownerId()).isEqualTo(userId);
        assertThat(upload.getValue().purpose()).isEqualTo(MediaPurpose.VITRINE_POSTER);

        ArgumentCaptor<VitrinePosterEntity> saved = ArgumentCaptor.forClass(VitrinePosterEntity.class);
        InOrder order = inOrder(posters, storage);
        order.verify(posters).replace(eq(userId), eq(VitrinePosterStatus.PENDING), any());
        order.verify(posters).save(saved.capture());
        order.verify(storage).deleteQuietly("posters/" + userId + "/old.jpg");
        assertThat(saved.getValue().getStatus()).isEqualTo(VitrinePosterStatus.PENDING);
        assertThat(saved.getValue().getUserId()).isEqualTo(userId);
        assertThat(saved.getValue().getStorageKey()).isEqualTo("posters/" + userId + "/new.jpg");
        assertThat(saved.getValue().getFocalY()).isEqualByComparingTo("0.300");
        verify(audit).log(eq("VITRINE_POSTER"), any(), eq("VITRINE_POSTER_SUBMITTED"), eq(userId),
                eq(Map.of("focalY", "0.300")));
    }

    @Test
    void submit_withoutFocalY_centersTheImage_andDeletesNothingWithoutPreviousPending() {
        when(storage.storeImage(any(), any())).thenReturn("posters/x/new.jpg");

        service.submitPoster(UID, image(10), null);

        ArgumentCaptor<VitrinePosterEntity> saved = ArgumentCaptor.forClass(VitrinePosterEntity.class);
        verify(posters).save(saved.capture());
        assertThat(saved.getValue().getFocalY()).isEqualByComparingTo("0.5");
        verify(storage, never()).deleteQuietly(anyString());
    }

    @Test
    void submit_refusesAFocalOutsideZeroToOne_beforeStoring() {
        assertThatThrownBy(() -> service.submitPoster(UID, image(10), 1.2))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("vitrine-focal-y-invalid");
                });
        assertThatThrownBy(() -> service.submitPoster(UID, image(10), Double.NaN))
                .isInstanceOf(YadonyBusinessException.class);
        verify(storage, never()).storeImage(any(), any());
    }

    @Test
    void submit_refusesAMissingOrTooLargeFile() {
        assertThatThrownBy(() -> service.submitPoster(UID, null, 0.5))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.submitPoster(UID, image(0), 0.5))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("file-missing"));
        assertThatThrownBy(() -> service.submitPoster(UID, image(5 * 1024 * 1024 + 1), 0.5))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE));
        verify(storage, never()).storeImage(any(), any());
    }

    @Test
    void submit_refusesAnAccountThatIsNotGpPro_beforeStoring() {
        user.setGpPro(false);
        assertThatThrownBy(() -> service.submitPoster(UID, image(10), 0.5))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("vitrine-gp-pro-only"));
        verifyNoInteractions(storage);
    }

    @Test
    void submit_badgeLostWhileUploading_deletesTheNewFile() {
        when(storage.storeImage(any(), any())).thenReturn("posters/x/new.jpg");
        UserEntity revoked = new UserEntity();
        revoked.setGpPro(false);
        when(users.findByIdForUpdate(userId)).thenReturn(Optional.of(revoked));

        assertThatThrownBy(() -> service.submitPoster(UID, image(10), 0.5))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("vitrine-gp-pro-only"));
        verify(storage).deleteQuietly("posters/x/new.jpg");
        verify(posters, never()).save(any());
    }

    // ---- phrase d'accroche ----

    @Test
    void tagline_isSavedTrimmed_andAudited() {
        stubPosters(null, null, null);

        VitrineResponse r = service.updateTagline(UID, "  Ponctuel et soigneux  ");

        assertThat(user.getTagline()).isEqualTo("Ponctuel et soigneux");
        assertThat(r.tagline()).isEqualTo("Ponctuel et soigneux");
        verify(users).save(user);
        verify(audit).log("USER", userId, "VITRINE_TAGLINE_UPDATED", userId, Map.of("cleared", false));
    }

    @Test
    void tagline_blankClearsIt() {
        stubPosters(null, null, null);
        user.setTagline("Ancienne");

        assertThat(service.updateTagline(UID, " ").tagline()).isNull();
        assertThat(user.getTagline()).isNull();
        verify(audit).log("USER", userId, "VITRINE_TAGLINE_UPDATED", userId, Map.of("cleared", true));
    }

    @Test
    void tagline_withAPhoneNumberIsRefused_andNothingIsSaved() {
        assertThatThrownBy(() -> service.updateTagline(UID, "Appelez le 77 123 45 67"))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("vitrine-tagline-contact"));
        verify(users, never()).save(any());
        verifyNoInteractions(audit);
    }

    @Test
    void tagline_refusedForAnAccountThatIsNotGpPro() {
        user.setGpPro(false);
        assertThatThrownBy(() -> service.updateTagline(UID, "Bonjour"))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    }
}
