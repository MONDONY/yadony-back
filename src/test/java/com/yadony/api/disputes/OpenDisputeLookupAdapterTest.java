package com.yadony.api.disputes;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenDisputeLookupAdapterTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 26, 16, 0);

    private final DisputeRepository repository = mock(DisputeRepository.class);
    private final OpenDisputeLookupAdapter lookup = new OpenDisputeLookupAdapter(repository);
    private final UUID bidId = UUID.randomUUID();

    @Test
    void earlierOpenDisputeOfAnotherType_isFound_whetherTheNewOneIsSavedOrNot() {
        DisputeEntity first = dispute(DisputeTypes.HANDOVER_UNCONFIRMED, "OPEN", T0);
        given(first);
        assertThat(lookup.hasEarlierOpenDispute(bidId, DisputeTypes.SENDER_NO_SHOW_UNCONTESTED)).isTrue();

        given(first, dispute(DisputeTypes.SENDER_NO_SHOW_UNCONTESTED, "OPEN", T0.plusDays(1)));
        assertThat(lookup.hasEarlierOpenDispute(bidId, DisputeTypes.SENDER_NO_SHOW_UNCONTESTED)).isTrue();
    }

    /** Deux litiges ouverts au même passage : le plus ancien prévient toujours, jamais zéro message. */
    @Test
    void theOldestDispute_hasNoEarlierOne() {
        given(dispute(DisputeTypes.HANDOVER_UNCONFIRMED, "OPEN", T0),
                dispute(DisputeTypes.SENDER_NO_SHOW_UNCONTESTED, "OPEN", T0.plusSeconds(1)));

        assertThat(lookup.hasEarlierOpenDispute(bidId, DisputeTypes.HANDOVER_UNCONFIRMED)).isFalse();
    }

    @Test
    void resolvedDisputes_doNotCount() {
        DisputeEntity resolved = dispute(DisputeTypes.HANDOVER_UNCONFIRMED, "RESOLVED", T0);
        given(resolved);

        assertThat(lookup.hasEarlierOpenDispute(bidId, DisputeTypes.SENDER_NO_SHOW_UNCONTESTED)).isFalse();
        assertThat(lookup.hasOtherOpenDispute(bidId, UUID.randomUUID())).isFalse();
    }

    @Test
    void otherOpenDispute_ignoresTheResolvedOneItself() {
        DisputeEntity one = dispute(DisputeTypes.HANDOVER_UNCONFIRMED, "OPEN", T0);
        DisputeEntity two = dispute(DisputeTypes.SENDER_NO_SHOW_UNCONTESTED, "OPEN", T0.plusDays(1));
        given(one, two);
        assertThat(lookup.hasOtherOpenDispute(bidId, one.getId())).isTrue();

        given(one);
        assertThat(lookup.hasOtherOpenDispute(bidId, one.getId())).isFalse();
    }

    @Test
    void withoutParcel_nothingIsOpen() {
        assertThat(lookup.hasOtherOpenDispute(null, UUID.randomUUID())).isFalse();
        assertThat(lookup.hasEarlierOpenDispute(null, "X")).isFalse();
    }

    private void given(DisputeEntity... disputes) {
        when(repository.findByBidIdIn(any())).thenReturn(List.of(disputes));
    }

    private DisputeEntity dispute(String type, String status, LocalDateTime createdAt) {
        DisputeEntity d = new DisputeEntity();
        d.setBidId(bidId);
        d.setType(type);
        d.setStatus(status);
        ReflectionTestUtils.setField(d, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(d, "createdAt", createdAt);
        return d;
    }
}
