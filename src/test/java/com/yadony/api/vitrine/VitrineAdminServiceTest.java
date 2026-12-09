package com.yadony.api.vitrine;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.vitrine.dto.AdminVitrinePosterRow;
import com.yadony.api.vitrine.events.VitrinePosterReviewedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VitrineAdminServiceTest {

    @Mock VitrinePosterRepository posters;
    @Mock UserRepository users;
    @Mock StorageService storage;
    @Mock AuditService audit;
    @Mock ApplicationEventPublisher events;

    private VitrineAdminService service;
    private final UUID adminId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private final UUID posterId = UUID.randomUUID();
    private VitrinePosterEntity pending;

    @BeforeEach
    void setUp() {
        service = new VitrineAdminService(posters, users, storage, audit, events);
        pending = poster(posterId, VitrinePosterStatus.PENDING, "posters/u/new.jpg");
        lenient().when(posters.findById(posterId)).thenReturn(Optional.of(pending));
        UserEntity owner = new UserEntity();
        owner.setGpPro(true);
        lenient().when(users.findByIdForUpdate(userId)).thenReturn(Optional.of(owner));
        lenient().when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(inv -> "https://r2.test/" + inv.getArgument(0));
    }

    private VitrinePosterEntity poster(UUID id, VitrinePosterStatus status, String key) {
        VitrinePosterEntity p = new VitrinePosterEntity() {
            @Override public UUID getId() { return id; }
            @Override public LocalDateTime getCreatedAt() { return LocalDateTime.of(2026, 12, 9, 8, 0); }
        };
        p.setUserId(userId);
        p.setStatus(status);
        p.setStorageKey(key);
        p.setFocalY(new BigDecimal("0.400"));
        return p;
    }

    @Test
    void approve_replacesTheLivePosterFirst_thenApproves_audits_notifies_andDeletesTheOldFile() {
        VitrinePosterEntity live = poster(UUID.randomUUID(), VitrinePosterStatus.APPROVED, "posters/u/live.jpg");
        when(posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.APPROVED)).thenReturn(Optional.of(live));
        when(posters.decide(eq(posterId), eq(VitrinePosterStatus.APPROVED), isNull(), eq(adminId), any()))
                .thenReturn(1);

        service.approve(posterId, adminId);

        InOrder order = inOrder(posters);
        order.verify(posters).replace(eq(userId), eq(VitrinePosterStatus.APPROVED), any());
        order.verify(posters).decide(eq(posterId), eq(VitrinePosterStatus.APPROVED), isNull(), eq(adminId), any());
        verify(audit).log("VITRINE_POSTER", posterId, "VITRINE_POSTER_APPROVED", adminId,
                Map.of("userId", userId.toString()));
        verify(events).publishEvent(new VitrinePosterReviewedEvent(userId, true, null));
        verify(storage).deleteQuietly("posters/u/live.jpg");
    }

    @Test
    void approve_firstPoster_deletesNothing() {
        when(posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.APPROVED)).thenReturn(Optional.empty());
        when(posters.decide(any(), any(), any(), any(), any())).thenReturn(1);

        service.approve(posterId, adminId);

        verify(storage, never()).deleteQuietly(anyString());
    }

    @Test
    void approve_alreadyHandledPosterIs409_andChangesNothing() {
        pending.setStatus(VitrinePosterStatus.REJECTED);

        assertThatThrownBy(() -> service.approve(posterId, adminId))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getErrorCode()).isEqualTo("vitrine-poster-not-pending");
                });
        verify(posters, never()).replace(any(), any(), any());
        verifyNoInteractions(events, audit);
    }

    @Test
    void approve_lostRace_is409() {
        when(posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.APPROVED)).thenReturn(Optional.empty());
        when(posters.decide(any(), any(), any(), any(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.approve(posterId, adminId))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(events);
    }

    @Test
    void unknownPosterIs404() {
        UUID other = UUID.randomUUID();
        when(posters.findById(other)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.reject(other, adminId, VitrinePosterRejectReason.OTHER))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getErrorCode()).isEqualTo("vitrine-poster-not-found");
                });
    }

    @Test
    void reject_recordsTheReason_audits_notifies_andDeletesTheFile() {
        when(posters.decide(eq(posterId), eq(VitrinePosterStatus.REJECTED), eq(VitrinePosterRejectReason.LINK),
                eq(adminId), any())).thenReturn(1);

        service.reject(posterId, adminId, VitrinePosterRejectReason.LINK);

        verify(posters, never()).replace(any(), any(), any());
        verify(audit).log("VITRINE_POSTER", posterId, "VITRINE_POSTER_REJECTED", adminId,
                Map.of("userId", userId.toString(), "reason", "LINK"));
        verify(events).publishEvent(new VitrinePosterReviewedEvent(userId, false, VitrinePosterRejectReason.LINK));
        verify(storage).deleteQuietly("posters/u/new.jpg");
    }

    @Test
    void reject_alreadyHandledPosterIs409() {
        pending.setStatus(VitrinePosterStatus.REPLACED);

        assertThatThrownBy(() -> service.reject(posterId, adminId, VitrinePosterRejectReason.BLURRY))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(events);
    }

    @Test
    void reject_withoutReasonIs422() {
        assertThatThrownBy(() -> service.reject(posterId, adminId, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
    }

    @Test
    void list_showsTheQueueWithTheLivePosterOfEachGpPro() {
        when(posters.findByStatusOrderByCreatedAtAsc(eq(VitrinePosterStatus.PENDING), any()))
                .thenReturn(new PageImpl<>(List.of(pending), PageRequest.of(0, 20), 1));
        UserEntity owner = new UserEntity() {
            @Override public UUID getId() { return userId; }
        };
        owner.setFirstName("Awa");
        owner.setLastName("Diallo");
        owner.setBusinessName("Awa Express");
        when(users.findAllById(List.of(userId))).thenReturn(List.of(owner));
        VitrinePosterEntity live = poster(UUID.randomUUID(), VitrinePosterStatus.APPROVED, "posters/u/live.jpg");
        when(posters.findByUserIdInAndStatus(List.of(userId), VitrinePosterStatus.APPROVED)).thenReturn(List.of(live));

        Page<AdminVitrinePosterRow> page = service.list(VitrinePosterStatus.PENDING, 0, 20);

        assertThat(page.getContent()).containsExactly(new AdminVitrinePosterRow(posterId, userId,
                owner.adminDisplayName(), "Awa Express", "https://r2.test/posters/u/new.jpg", 0.4,
                LocalDateTime.of(2026, 12, 9, 8, 0), "https://r2.test/posters/u/live.jpg"));
    }

    @Test
    void list_withoutLivePoster_andUnknownUser() {
        when(posters.findByStatusOrderByCreatedAtAsc(eq(VitrinePosterStatus.PENDING), any()))
                .thenReturn(new PageImpl<>(List.of(pending), PageRequest.of(0, 20), 1));
        when(users.findAllById(List.of(userId))).thenReturn(List.of());
        when(posters.findByUserIdInAndStatus(List.of(userId), VitrinePosterStatus.APPROVED)).thenReturn(List.of());

        AdminVitrinePosterRow row = service.list(VitrinePosterStatus.PENDING, -1, 500).getContent().get(0);

        assertThat(row.liveImageUrl()).isNull();
        assertThat(row.businessName()).isNull();
        assertThat(row.displayName()).isEqualTo(UserEntity.UNKNOWN_DISPLAY_NAME);
    }

    @Test
    void approve_ownerNoLongerGpPro_is409_andChangesNothing() {
        when(users.findByIdForUpdate(userId)).thenReturn(Optional.of(new UserEntity()));

        assertThatThrownBy(() -> service.approve(posterId, adminId))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getErrorCode()).isEqualTo("vitrine-poster-owner-not-gp-pro");
                });
        verify(posters, never()).replace(any(), any(), any());
        verify(posters, never()).decide(any(), any(), any(), any(), any());
        verifyNoInteractions(events, audit);
        verify(storage, never()).deleteQuietly(anyString());
    }
}
