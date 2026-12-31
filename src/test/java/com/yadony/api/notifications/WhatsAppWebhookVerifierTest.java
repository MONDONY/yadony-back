package com.yadony.api.notifications;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

class WhatsAppWebhookVerifierTest {

    static final String SECRET = "secret-app-meta";
    static final String TOKEN = "jeton-de-verification";

    private final WhatsAppWebhookVerifier verifier = new WhatsAppWebhookVerifier(SECRET, TOKEN);
    private final byte[] body = "{\"entry\":[]}".getBytes(StandardCharsets.UTF_8);

    static String sign(byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void signatureValide() throws Exception {
        assertThat(verifier.signatureValid(body, sign(body))).isTrue();
        assertThat(verifier.signatureValid(body, "sha256=" + sign(body).substring(7).toUpperCase(Locale.ROOT))).isTrue();
    }

    @Test
    void signatureRefusee() throws Exception {
        assertThat(verifier.signatureValid("{}".getBytes(StandardCharsets.UTF_8), sign(body))).isFalse();
        assertThat(verifier.signatureValid(body, sign(body).substring(7))).isFalse();
        assertThat(verifier.signatureValid(body, "sha256=")).isFalse();
        assertThat(verifier.signatureValid(body, null)).isFalse();
        assertThat(verifier.signatureValid(null, sign(body))).isFalse();
    }

    @Test
    void sansSecret_toutEstRefuse() throws Exception {
        assertThat(new WhatsAppWebhookVerifier("", TOKEN).signatureValid(body, sign(body))).isFalse();
        assertThat(new WhatsAppWebhookVerifier(null, null).signatureValid(body, sign(body))).isFalse();
    }

    @Test
    void jetonDeVerification() {
        assertThat(verifier.verifyTokenValid(TOKEN)).isTrue();
        assertThat(verifier.verifyTokenValid("autre")).isFalse();
        assertThat(verifier.verifyTokenValid(null)).isFalse();
        // Jeton non configuré : un appel sans jeton ne doit pas passer pour bon.
        assertThat(new WhatsAppWebhookVerifier(SECRET, "").verifyTokenValid("")).isFalse();
    }
}
