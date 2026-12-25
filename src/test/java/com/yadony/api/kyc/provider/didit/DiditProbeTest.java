package com.yadony.api.kyc.provider.didit;

import com.yadony.api.common.supervision.ObservedService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class DiditProbeTest {

    private static DiditProperties properties(String key) {
        return new DiditProperties("https://didit.example.test", key, "wf", "secret", "sandbox");
    }

    @Test
    @DisplayName("lit une session inexistante : le 404 attendu n'est pas une erreur")
    void pingsUnknownSession() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://didit.example.test/v3/session/00000000-0000-0000-0000-000000000000/decision/"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("x-api-key", "key"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        DiditProbe probe = new DiditProbe(new DiditClient(builder.build(), properties("key")), properties("key"));
        probe.check();

        server.verify();
        assertThat(probe.service()).isEqualTo(ObservedService.IDENTITY);
        assertThat(probe.enabled()).isTrue();
    }

    @Test
    void disabledWithoutKey() {
        assertThat(new DiditProbe(null, properties(" ")).enabled()).isFalse();
        assertThat(new DiditProbe(null, properties(null)).enabled()).isFalse();
    }
}
