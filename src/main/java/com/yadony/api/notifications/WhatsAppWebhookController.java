package com.yadony.api.notifications;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Set;

/**
 * Avis de livraison de Meta pour les codes envoyés par WhatsApp. Sans jeton Firebase : la signature
 * authentifie l'appelant. Meta rejoue pendant 7 jours un avis non acquitté : une signature valide
 * reçoit donc toujours 200, même quand l'avis ne nous concerne pas.
 */
@RestController
@RequestMapping("/notifications/whatsapp/webhook")
public class WhatsAppWebhookController {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppWebhookController.class);

    /**
     * Erreurs qui touchent notre compte et non un destinataire : jeton (190), compte restreint (368,
     * 131031), paiement (131042), modèle absent, en pause ou désactivé (132001, 132015, 132016). Plus
     * aucun code ne part : ERROR, donc Sentry.
     */
    static final Set<Integer> ACCOUNT_ERRORS = Set.of(190, 368, 131031, 131042, 132001, 132015, 132016);

    private final WhatsAppWebhookVerifier verifier;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher events;
    private final String phoneNumberId;

    public WhatsAppWebhookController(WhatsAppWebhookVerifier verifier, ObjectMapper objectMapper,
                                     ApplicationEventPublisher events,
                                     @Value("${app.whatsapp.phone-number-id:}") String phoneNumberId) {
        this.verifier = verifier;
        this.objectMapper = objectMapper;
        this.events = events;
        this.phoneNumberId = phoneNumberId;
    }

    /** Enregistrement de l'adresse chez Meta : renvoyer le défi, en texte brut, si le jeton est le nôtre. */
    @GetMapping(produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> subscribe(@RequestParam(name = "hub.mode", required = false) String mode,
                                            @RequestParam(name = "hub.verify_token", required = false) String token,
                                            @RequestParam(name = "hub.challenge", required = false) String challenge) {
        if (!"subscribe".equals(mode) || challenge == null || !verifier.verifyTokenValid(token)) {
            return ResponseEntity.status(403).build();
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(challenge);
    }

    @PostMapping
    public ResponseEntity<Void> receive(@RequestBody(required = false) byte[] body,
                                        @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature) {
        if (!verifier.signatureValid(body, signature)) {
            log.warn("Webhook WhatsApp refusé (signature {})", signature == null ? "absente" : "invalide");
            return ResponseEntity.status(401).build();
        }
        try {
            for (JsonNode entry : objectMapper.readTree(body).path("entry")) {
                for (JsonNode change : entry.path("changes")) {
                    publishStatuses(change.path("value"));
                }
            }
        } catch (IOException e) {
            log.warn("Webhook WhatsApp illisible malgré une signature valide");
        }
        return ResponseEntity.ok().build();
    }

    private void publishStatuses(JsonNode value) {
        if (!phoneNumberId.equals(value.path("metadata").path("phone_number_id").asText())) {
            return;
        }
        for (JsonNode status : value.path("statuses")) {
            String messageId = status.path("id").asText();
            if (messageId.isBlank()) {
                continue;
            }
            JsonNode error = status.path("errors").path(0).path("code");
            Integer errorCode = error.canConvertToInt() ? error.asInt() : null;
            if (errorCode != null) {
                logFailure(errorCode);
            }
            events.publishEvent(new WhatsAppMessageStatusEvent(messageId, status.path("status").asText(), errorCode));
        }
    }

    /** Le code seulement : le texte de Meta peut reprendre le numéro du destinataire. */
    private static void logFailure(int errorCode) {
        if (ACCOUNT_ERRORS.contains(errorCode)) {
            log.error("[WhatsApp] Envoi des codes en panne : erreur de compte Meta {}", errorCode);
        } else {
            log.info("[WhatsApp] Code non livré (erreur Meta {})", errorCode);
        }
    }
}
