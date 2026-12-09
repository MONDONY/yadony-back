package com.yadony.api.vitrine;

import com.yadony.api.common.media.MediaKeys;
import com.yadony.api.common.media.PhotoReconciliationService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VitrinePosterReferenceSourceTest {

    private final VitrinePosterRepository repo = mock(VitrinePosterRepository.class);
    private final VitrinePosterReferenceSource source = new VitrinePosterReferenceSource(repo);

    @Test
    void declaresItsOwnPrefix_knownToStorage_andReconciled() {
        assertThat(source.prefixes()).containsExactly("posters/");
        assertThat(source.dedicated()).isTrue();
        assertThat(MediaKeys.KNOWN_PREFIXES).contains("posters/");
        assertThat(PhotoReconciliationService.RECONCILED_PREFIXES).contains("posters/");
    }

    @Test
    void claimsEveryPosterKey_legacyUrlsNormalized() {
        when(repo.findStorageKeysMatchingIncludingDeleted("posters/")).thenReturn(List.of(
                "posters/u/a.jpg", "https://r2.example/bucket/posters/u/b.jpg?X-Amz=1", "users/u/avatar.jpg"));

        assertThat(source.referencedKeys("posters/")).containsExactlyInAnyOrder("posters/u/a.jpg", "posters/u/b.jpg");
    }
}
