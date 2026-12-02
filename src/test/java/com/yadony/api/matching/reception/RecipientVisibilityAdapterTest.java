package com.yadony.api.matching.reception;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Destinataires masqués au voyageur pour la liste « à confirmer » : même règle que la fiche, une lecture par lot. */
class RecipientVisibilityAdapterTest {

    private final BidRecipientLinkRepository links = mock(BidRecipientLinkRepository.class);
    private final RecipientVisibilityAdapter adapter = new RecipientVisibilityAdapter(links);

    @Test
    void onlyDeclinedLinksHideTheRecipient_inOneQueryForTheWholeBatch() {
        UUID declined = UUID.randomUUID();
        UUID confirmed = UUID.randomUUID();
        UUID pending = UUID.randomUUID();
        UUID withoutLink = UUID.randomUUID();
        when(links.findByBidIdIn(any())).thenReturn(List.of(
                link(declined, ReceptionLinkStatus.DECLINED),
                link(confirmed, ReceptionLinkStatus.CONFIRMED),
                link(pending, ReceptionLinkStatus.PENDING)));

        Set<UUID> hidden = adapter.hiddenFromTraveler(List.of(declined, confirmed, pending, withoutLink, declined));

        assertThat(hidden).containsExactly(declined);
        verify(links).findByBidIdIn(Set.of(declined, confirmed, pending, withoutLink));
        verifyNoMoreInteractions(links);
        // La règle reste celle de la fiche du colis.
        for (ReceptionLinkStatus status : ReceptionLinkStatus.values()) {
            assertThat(status.hidesRecipientFromTraveler()).as("%s", status)
                    .isEqualTo(status == ReceptionLinkStatus.DECLINED);
        }
    }

    @Test
    void emptyOrMissingBatch_readsNothing() {
        assertThat(adapter.hiddenFromTraveler(List.of())).isEmpty();
        assertThat(adapter.hiddenFromTraveler(null)).isEmpty();
        verifyNoInteractions(links);
    }

    private static BidRecipientLinkEntity link(UUID bidId, ReceptionLinkStatus status) {
        BidRecipientLinkEntity link = new BidRecipientLinkEntity(bidId, UUID.randomUUID());
        link.respond(status, OffsetDateTime.now());
        return link;
    }
}
