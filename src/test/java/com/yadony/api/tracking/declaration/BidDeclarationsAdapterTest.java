package com.yadony.api.tracking.declaration;

import com.yadony.api.matching.dto.BidDeclarationResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Déclarations de la fiche du colis : lesquelles, dans quel ordre, quels champs, interrupteur. */
@ExtendWith(MockitoExtension.class)
class BidDeclarationsAdapterTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

    @Mock HandoverDeclarationRepository declarations;

    private final UUID bidId = UUID.randomUUID();
    private BidDeclarationsAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = newAdapter(true);
    }

    @Test
    void openAndContested_alwaysShown_closedOnlyIfRecent_inTheRepositoryOrder() {
        HandoverDeclarationEntity pendingDelivery = declaration(DeclarationStage.DELIVERY, DeclarationStatus.PENDING,
                DeclarationParty.TRAVELER, NOW_UTC.minusDays(30));
        pendingDelivery.setAutoConfirmAt(NOW_UTC.plusHours(40));
        HandoverDeclarationEntity contested = declaration(DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED,
                DeclarationParty.SENDER, NOW_UTC.minusDays(20));
        HandoverDeclarationEntity recentConfirmed = declaration(DeclarationStage.HANDOVER,
                DeclarationStatus.CONFIRMED, DeclarationParty.SENDER, NOW_UTC.minusDays(6));
        HandoverDeclarationEntity oldWithdrawn = declaration(DeclarationStage.HANDOVER, DeclarationStatus.WITHDRAWN,
                DeclarationParty.SENDER, NOW_UTC.minusDays(8));
        HandoverDeclarationEntity asked = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED,
                DeclarationParty.SENDER, NOW_UTC.minusDays(40));
        HandoverDeclarationEntity denied = declaration(DeclarationStage.DELIVERY, DeclarationStatus.DENIED,
                DeclarationParty.TRAVELER, NOW_UTC.minusDays(40));
        when(declarations.findByBidIdOrderByCreatedAtDesc(bidId)).thenReturn(List.of(pendingDelivery, contested,
                recentConfirmed, oldWithdrawn, asked, denied));

        List<BidDeclarationResponse> list = adapter.declarationsOf(bidId);

        assertThat(list).extracting(BidDeclarationResponse::id).containsExactly(pendingDelivery.getId(),
                contested.getId(), recentConfirmed.getId(), asked.getId(), denied.getId());
        assertThat(list.get(0)).isEqualTo(new BidDeclarationResponse(pendingDelivery.getId(), "DELIVERY", "PENDING",
                "TRAVELER", NOW_UTC.plusHours(40)));
        assertThat(list.get(1)).isEqualTo(new BidDeclarationResponse(contested.getId(), "HANDOVER", "CONTESTED",
                "SENDER", null));
    }

    @Test
    void closedDeclaration_withoutUpdatedAt_fallsBackOnItsCreationDate() {
        HandoverDeclarationEntity superseded = declaration(DeclarationStage.DELIVERY, DeclarationStatus.SUPERSEDED,
                DeclarationParty.TRAVELER, null);
        ReflectionTestUtils.setField(superseded, "createdAt", NOW_UTC.minusDays(1));
        HandoverDeclarationEntity undated = declaration(DeclarationStage.DELIVERY, DeclarationStatus.AUTO_CONFIRMED,
                DeclarationParty.TRAVELER, null);
        when(declarations.findByBidIdOrderByCreatedAtDesc(bidId)).thenReturn(List.of(superseded, undated));

        assertThat(adapter.declarationsOf(bidId)).extracting(BidDeclarationResponse::id)
                .containsExactly(superseded.getId());
    }

    @Test
    void noDeclaration_isAnEmptyList() {
        when(declarations.findByBidIdOrderByCreatedAtDesc(bidId)).thenReturn(List.of());

        assertThat(adapter.declarationsOf(bidId)).isEmpty();
    }

    @Test
    void flagOff_isAnEmptyList_withoutReadingTheDatabase() {
        assertThat(newAdapter(false).declarationsOf(bidId)).isEmpty();
        assertThat(adapter.declarationsOf(null)).isEmpty();

        verifyNoInteractions(declarations);
    }

    @Test
    void response_neverCarriesAPhotoKeyOrAPerson() {
        // La forme même du DTO : identifiant, étape, statut, partie, échéance. Rien d'autre ne peut sortir.
        assertThat(BidDeclarationResponse.class.getRecordComponents())
                .extracting(java.lang.reflect.RecordComponent::getName)
                .containsExactly("id", "stage", "status", "declaredBy", "autoConfirmAt");
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private BidDeclarationsAdapter newAdapter(boolean enabled) {
        DeclarationProperties props = new DeclarationProperties(enabled, null, null, null, null, LocalTime.of(22, 0),
                LocalTime.of(7, 0), null, null, null, null);
        return new BidDeclarationsAdapter(declarations, props, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private HandoverDeclarationEntity declaration(DeclarationStage stage, DeclarationStatus status,
                                                 DeclarationParty party, LocalDateTime updatedAt) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        ReflectionTestUtils.setField(d, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(d, "updatedAt", updatedAt);
        d.setBidId(bidId);
        d.setStage(stage);
        d.setStatus(status);
        d.setDeclaredBy(party);
        d.setDeclarationPhotoKey("tracking/" + bidId + "/photo.jpg");
        d.setDeclarerId(UUID.randomUUID());
        return d;
    }
}
