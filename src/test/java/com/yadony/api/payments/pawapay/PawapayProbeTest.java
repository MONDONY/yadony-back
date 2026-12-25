package com.yadony.api.payments.pawapay;

import com.yadony.api.common.supervision.ObservedService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class PawapayProbeTest {

    private final PawapayClient client = mock(PawapayClient.class);

    private PawapayProbe probe(boolean enabled) {
        return new PawapayProbe(client, new PawapayProperties(enabled, "https://api.example.test", "t", true, 15,
                "https://example.test", "a%s", "b%s", "c", null));
    }

    @Test
    void readsBalancesOnlyWhenPawapayIsUsed() {
        assertThat(probe(false).enabled()).isFalse();
        PawapayProbe probe = probe(true);
        assertThat(probe.enabled()).isTrue();
        assertThat(probe.service()).isEqualTo(ObservedService.MOBILE_MONEY);
        probe.check();
        verify(client).walletBalances();
    }
}
