package com.yadony.api.disputes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Réponse de {@code disputes/} au port des déclarations : litige tranché par l'admin, retrait d'une partie exclu. */
@ExtendWith(MockitoExtension.class)
class DisputeDeclarationLookupTest {

    @Mock DisputeRepository disputeRepository;

    @Test
    void hasAdminDecidedDispute_asksTheRepository_excludingWithdrawals() {
        UUID bidId = UUID.randomUUID();
        when(disputeRepository.existsDecidedByAdmin(bidId, DisputeTypes.DELIVERY_DECLARATION_TYPES,
                DisputeTypes.RESOLUTION_WITHDRAWN_BY_PARTY)).thenReturn(true);

        assertThat(new DisputeDeclarationLookup(disputeRepository)
                .hasAdminDecidedDispute(bidId, DisputeTypes.DELIVERY_DECLARATION_TYPES)).isTrue();
    }

    @Test
    void hasAdminDecidedDispute_withoutBidOrTypes_isFalse_withoutQuery() {
        DisputeDeclarationLookup lookup = new DisputeDeclarationLookup(disputeRepository);

        assertThat(lookup.hasAdminDecidedDispute(null, DisputeTypes.DELIVERY_DECLARATION_TYPES)).isFalse();
        assertThat(lookup.hasAdminDecidedDispute(UUID.randomUUID(), List.of())).isFalse();
        assertThat(lookup.hasAdminDecidedDispute(UUID.randomUUID(), null)).isFalse();
        verifyNoInteractions(disputeRepository);
    }
}
