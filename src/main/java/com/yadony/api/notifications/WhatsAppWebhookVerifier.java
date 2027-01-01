package com.yadony.api.notifications;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/** Authenticité des appels de Meta. Tout est refusé tant que les secrets ne sont pas posés. */
@Component
public class WhatsAppWebhookVerifier {

    private static final String PREFIX = "sha256=";

    private final String appSecret;
    private final String verifyToken;

    public WhatsAppWebhookVerifier(@Value("${app.whatsapp.app-secret:}") String appSecret,
                                   @Value("${app.whatsapp.webhook-verify-token:}") String verifyToken) {
        this.appSecret = appSecret;
        this.verifyToken = verifyToken;
    }

    /** {@code X-Hub-Signature-256} : HMAC-SHA256 du corps brut, avec le secret de l'application Meta. */
    public boolean signatureValid(byte[] rawBody, String signatureHeader) {
        if (isBlank(appSecret) || rawBody == null || signatureHeader == null || !signatureHeader.startsWith(PREFIX)) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(appSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return sameText(HexFormat.of().formatHex(mac.doFinal(rawBody)),
                    signatureHeader.substring(PREFIX.length()).trim().toLowerCase(Locale.ROOT));
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /** Jeton choisi par nous et saisi chez Meta, envoyé à l'enregistrement de l'adresse du webhook. */
    public boolean verifyTokenValid(String token) {
        return !isBlank(verifyToken) && token != null && sameText(verifyToken, token);
    }

    private static boolean sameText(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
