package com.yadony.api.disputes;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DisputeTypesLinkTest {

    @Test
    void linksSenderNoShowCancellation_coversContestedAndUncontestedOnly() {
        assertThat(DisputeTypes.linksSenderNoShowCancellation(DisputeTypes.SENDER_NO_SHOW_CONTESTED)).isTrue();
        assertThat(DisputeTypes.linksSenderNoShowCancellation(DisputeTypes.SENDER_NO_SHOW_UNCONTESTED)).isTrue();
        assertThat(DisputeTypes.linksSenderNoShowCancellation(DisputeTypes.HANDOVER_UNCONFIRMED)).isFalse();
        assertThat(DisputeTypes.linksSenderNoShowCancellation("RECIPIENT_NO_SHOW_CONTESTED")).isFalse();
        assertThat(DisputeTypes.linksSenderNoShowCancellation(null)).isFalse();
    }

    @Test
    void isHandover_stillRoutesOnlyTheHistoricalDispute() {
        assertThat(DisputeTypes.isHandover(DisputeTypes.SENDER_NO_SHOW_CONTESTED)).isTrue();
        assertThat(DisputeTypes.isHandover(DisputeTypes.SENDER_NO_SHOW_UNCONTESTED)).isFalse();
    }
}
