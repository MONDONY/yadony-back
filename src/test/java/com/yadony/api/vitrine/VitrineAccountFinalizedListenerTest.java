package com.yadony.api.vitrine;

import com.yadony.api.auth.events.UserFinalizedEvent;
import com.yadony.api.common.StorageService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VitrineAccountFinalizedListenerTest {

    @Test
    void deletesEveryPosterFile_andSoftDeletesTheRows() {
        VitrinePosterRepository repo = mock(VitrinePosterRepository.class);
        StorageService storage = mock(StorageService.class);
        UUID userId = UUID.randomUUID();
        VitrinePosterEntity live = new VitrinePosterEntity();
        live.setStorageKey("posters/u/live.jpg");
        VitrinePosterEntity pending = new VitrinePosterEntity();
        pending.setStorageKey("posters/u/new.jpg");
        when(repo.findByUserId(userId)).thenReturn(List.of(live, pending));

        new VitrineAccountFinalizedListener(repo, storage).onUserFinalized(new UserFinalizedEvent(userId, com.yadony.api.auth.FinalizationReason.HARD_IMMEDIATE));

        verify(storage).deleteQuietly("posters/u/live.jpg");
        verify(storage).deleteQuietly("posters/u/new.jpg");
        assertThat(live.getDeletedAt()).isNotNull();
        assertThat(pending.getDeletedAt()).isNotNull();
        verify(repo).saveAll(List.of(live, pending));
    }
}
