package com.yadony.api.messaging;

import com.yadony.api.auth.UserPresenceView;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.messaging.dto.ConversationPresenceResponse;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.PageImpl;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Bornes de temps de la présence ; les règles de visibilité sont vérifiées sur la base (ConversationPresenceIT). */
class ConversationPresenceServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 27, 10, 0);

    private final ConversationRepository conversations = mock(ConversationRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final BlockVisibility blocks = mock(BlockVisibility.class);
    private final ConversationPresenceService service = new ConversationPresenceService(conversations, users, bids,
            blocks, Clock.fixed(Instant.parse("2026-12-27T10:00:00Z"), ZoneOffset.UTC));

    private final UUID me = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();

    private ConversationPresenceResponse.Item presenceSeenAt(LocalDateTime lastSeenAt) {
        when(blocks.blockedRelationIdsFor(me)).thenReturn(Set.of());
        when(conversations.findByParticipant(eq(me), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(new ConversationEntity(null, me, other, "conv_x"))));
        when(users.findPresenceByIds(Set.of(other))).thenReturn(List.of(new UserPresenceView() {
            @Override public UUID getId() { return other; }
            @Override public LocalDateTime getLastSeenAt() { return lastSeenAt; }
        }));
        List<ConversationPresenceResponse.Item> items = service.forUser(me, null).items();
        assertThat(items).hasSize(1);
        return items.getFirst();
    }

    @Test
    void ilYA119Secondes_enLigne() {
        assertThat(presenceSeenAt(NOW.minusSeconds(119)).online()).isTrue();
    }

    @Test
    void ilYA120Secondes_plusEnLigne() {
        ConversationPresenceResponse.Item item = presenceSeenAt(NOW.minusSeconds(120));

        assertThat(item.online()).isFalse();
        assertThat(item.lastSeenSecondsAgo()).isEqualTo(120);
    }

    @Test
    void horlogeEnAvance_jamaisNegatif() {
        ConversationPresenceResponse.Item item = presenceSeenAt(NOW.plusSeconds(5));

        assertThat(item.online()).isTrue();
        assertThat(item.lastSeenSecondsAgo()).isZero();
    }

    @Test
    void aucuneConversation_aucuneAutreRequete() {
        when(conversations.findByParticipant(eq(me), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));

        assertThat(service.forUser(me, null).items()).isEmpty();
        verify(users, never()).findPresenceByIds(anyCollection());
    }
}
