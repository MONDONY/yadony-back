package com.yadony.api.payments;

import com.stripe.StripeClient;
import com.yadony.api.common.supervision.ObservedService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class StripeProbeTest {

    @Test
    void readsPlatformBalance() throws Exception {
        StripeClient client = mock(StripeClient.class, Mockito.RETURNS_DEEP_STUBS);
        StripeProbe probe = new StripeProbe(client);
        probe.check();
        verify(client.v1().balance()).retrieve();
        assertThat(probe.service()).isEqualTo(ObservedService.STRIPE);
        assertThat(probe.enabled()).isTrue();
    }
}
