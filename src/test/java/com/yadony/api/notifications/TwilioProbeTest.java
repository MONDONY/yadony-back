package com.yadony.api.notifications;

import com.yadony.api.common.supervision.ObservedService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TwilioProbeTest {

    @Test
    void readsTheAccount() {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rest);
        server.expect(requestTo(TwilioProbe.ACCOUNT_URL + "AC1.json"))
                .andExpect(header("Authorization", "Basic QUMxOnRvaw=="))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        TwilioProbe probe = new TwilioProbe(rest, "AC1", "tok");
        probe.check();
        server.verify();
        assertThat(probe.service()).isEqualTo(ObservedService.SMS);
        assertThat(probe.enabled()).isTrue();
        assertThat(new TwilioProbe(rest, "AC1", "").enabled()).isFalse();
        assertThat(new TwilioProbe(rest, "", "tok").enabled()).isFalse();
    }
}
